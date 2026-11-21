(ns intemporal.debug.runtime
  "A manually scheduled interpreter of the production reducer. No engine loop."
  (:require [intemporal.core :as wf]
            [intemporal.debug.location :as location]
            [intemporal.internal.activity :as activity]
            [intemporal.internal.clock :as clock]
            [intemporal.internal.context :as ctx]
            [intemporal.internal.error :as error]
            [intemporal.internal.execution :as execution]
            [intemporal.internal.execution.common :as common]
            [intemporal.internal.fsm :as fsm]
            [intemporal.internal.runtime :as runtime]
            [intemporal.internal.workflow-registry :as registry]
            [intemporal.observer :as observer]
            [intemporal.protocol :as p]
            [intemporal.store :as store]
            [promesa.core :as prom]))

(def ^:private owner-id "doc-debug")
(def ^:private root-id "root")
(def ^:private replay-budget 1000)

(defn- counted-executor [registry calls]
  (let [delegate (runtime/make-vthreads-executor registry :default-timeout-ms nil)
        closed? (atom false)
        record! (fn [name args]
                  (when @closed? (throw (ex-info "Debug executor closed" {})))
                  (swap! calls conj {:activity name :args args}))]
    (reify p/IActivityExecutor
      (execute-activity [_ name args timeout]
        (record! name args)
        (p/execute-activity delegate name args timeout))
      (execute-activities-parallel [_ activities]
        (doseq [{:keys [activity-name args]} activities] (record! activity-name args))
        (p/execute-activities-parallel delegate activities))
      (shutdown-executor [_ grace]
        (reset! closed? true)
        (p/shutdown-executor delegate grace))
      (shutdown? [_] @closed?))))

(defn create
  "Create a fresh paused run. Creation persists only workflow-started."
  [{:keys [workflow args activities protocols] :as scenario}]
  (let [reg (activity/make-registry)
        calls (atom [])
        events (atom [])
        store (store/create-store :checked? true)
        obs (reify p/IWorkflowObserver (on-event [_ event] (swap! events conj event)))
        name (registry/register-workflow! workflow)]
    (doseq [[var f] activities]
      (activity/register-activity! reg f :name (str (symbol var))))
    (p/create-workflow! store
      {:workflow-id root-id :owner-id owner-id
       :started-event {:event-type :workflow-started :seq -1
                       :workflow-id root-id :workflow-fn-name name :args args
                       :timestamp (clock/now-ms)}})
    (atom {:store store :registry reg :protocols protocols :scenario scenario
           :calls calls :events events :observer obs :positions (atom {})
           :executor (counted-executor reg calls)
           :generation 0 :busy? false :disposed? false :trace [] :restarts 0})))

(defn- snapshots [store]
  ;; Discover descendants from durable creation markers, without reading store internals.
  (loop [pending [root-id] seen #{} result []]
    (if-let [id (first pending)]
      (if (seen id)
        (recur (rest pending) seen result)
        (let [s (p/load-snapshot store id)
              children (keep :child-workflow-id (:history s))]
          (recur (concat (rest pending) children) (conj seen id) (conj result s))))
      result)))

(defn- eligible? [now {:keys [run-state next-run-at]}]
  (or (= :runnable run-state)
      (and (= :waiting run-state) next-run-at (<= next-run-at now))))

(defn- source-location [positions response]
  (let [id (get-in response [:machine :workflow-id])
        {:keys [line by-seq]} (get positions id)
        command (:command response)
        seqs (case (:op command)
               :execute-activity [(get-in command [:effect :suspension :seq])]
               :execute-async (map :activity-seq (get-in command [:effect :runnable]))
               :commit-transition (keep :seq (get-in command [:transition :events]))
               nil)
        lines (distinct (keep #(get by-seq %) seqs))]
    {:workflow-id id :lines (vec (if (seq lines) lines (when line [line])))}))

(defn snapshot
  "UI model: histories and scheduling state are always read from the store."
  [session]
  (let [{:keys [store active last busy? disposed? fault trace calls events restarts scenario positions]} @session
        workflows (snapshots store)
        now (clock/now-ms)
        due (seq (keep :next-run-at workflows))
        ready? (some #(eligible? now %) workflows)
        finished? (every? #(= :terminal (:run-state %)) workflows)]
    {:workflows workflows :active active :last last :trace trace
     :location (source-location @positions (or active last))
     :calls @calls :events @events :restarts restarts :scenario scenario
     :busy? busy? :fault fault :finished? finished?
     :can-step? (boolean (and (not disposed?) (not busy?) (not fault) (or active ready?)))
     :next-op (if active (get-in active [:command :op]) :claim)
     :wait-ms (when due (max 0 (- (apply min due) now)))
     :message (cond disposed? "Disposed"
                    fault (str "Debugger error: " fault)
                    busy? "Executing one command…"
                    active (str "Next: " (name (get-in active [:command :op])))
                    ready? "Next: claim a runnable workflow"
                    finished? "All workflows are terminal"
                    due "Waiting for a deadline; expiry does not execute anything"
                    :else "Waiting for a signal, cancellation, or child completion")}))

(defn- replay! [env id snapshot]
  (let [started (first (:history snapshot))
        workflow (registry/resolve-workflow (:workflow-fn-name started))
        context (common/make-workflow-context id (:history snapshot)
                  (:registry env) (:observer env)
                  {:protocols (:protocols env) :owner-id owner-id
                   :now-ms (clock/now-ms)
                   :cancel-requested? (:cancel-requested? snapshot)})]
    (swap! (:positions env) dissoc id)
    (binding [ctx/*workflow-context* context
              location/*record!* (fn [line]
                                   (swap! (:positions env) update id
                                     #(-> % (assoc :line line)
                                          (assoc-in [:by-seq @(:seq-counter context)] line))))]
      (-> (prom/resolved (execution/execute-workflow-fn workflow (:args started)))
          (prom/then (fn [result]
                       (cond-> (assoc result :snapshot snapshot)
                         (= :failed (:status result)) (update :error error/throwable->map))))))))

(defn- failed-async [info error attempt now]
  [{:event-type :activity-failed :seq (:activity-seq info)
    :activity-name (:activity-name info) :error error :attempts attempt :timestamp now}
   {:event-type :async-failed :seq (:handle-seq info)
    :last-seq (:activity-seq info) :error error :timestamp now}])

(defn- async-events [info result now drain?]
  ;; Match the platform adapter's wire format; retries leave the handle unresolved.
  (let [{:keys [activity-name activity-seq handle-seq retry-policy attempt-state]} info
        attempt (activity/next-attempt attempt-state)]
    (if (= :success (:status result))
      [{:event-type :activity-completed :seq activity-seq :activity-name activity-name
        :result (:result result) :duration-ms (:duration result) :attempts attempt :timestamp now}
       {:event-type :async-completed :seq handle-seq :last-seq activity-seq
        :result (:result result) :timestamp now}]
      (let [infra? (activity/infrastructure-failure? (:exception result))
            retry? (boolean (and retry-policy (not infra?) (not drain?)
                                 (activity/should-retry? retry-policy (:exception result) attempt)))
            attempt-event (when-not infra?
                            (activity/attempt-failed-event activity-seq activity-name attempt
                              (:error result) (:duration result) retry?
                              (activity/retry-at retry-policy attempt retry?)))]
        (cond-> (if attempt-event [attempt-event] [])
          (not retry?) (into (failed-async info (:error result) attempt now)))))))

(defn- run-async! [env id {:keys [spent runnable drain?]}]
  (let [now (clock/now-ms)
        spent-events (mapcat #(failed-async % (get-in % [:attempt-state :error])
                                           (get-in % [:attempt-state :attempts]) now) spent)]
    (-> (p/execute-activities-parallel (:executor env) runnable)
        (prom/then
          (fn [results]
            {:transition {:workflow-id id :owner-id owner-id :kind :continue
                          :events (vec (concat spent-events
                                         (mapcat #(async-events %1 %2 now drain?) runnable results)))}})))))

(defn- emit! [obs id emissions]
  (doseq [{:keys [event status payload] :as emission} emissions]
    (observer/notify! obs
      (merge (dissoc emission :event)
             {:workflow-id id
              :event (if (= event :workflow-terminal)
                       (keyword (str "workflow-" (name status))) event)}
             (when (= event :workflow-terminal)
               (if (= status :completed) {:result payload} {:error payload}))))))

(defn- command! [env {:keys [machine command emissions]}]
  (let [id (:workflow-id machine)
        store (:store env)]
    (case (:op command)
      :load-snapshot {:type :snapshot-loaded :snapshot (p/load-snapshot store id)}
      :invoke-replay
      (if (>= (:iterations machine) replay-budget)
        {:type :shutdown}
        (-> (replay! env id (:snapshot command))
            (prom/then #(hash-map :type :replay-returned :replay % :now-ms (clock/now-ms)))))
      :commit-transition
      (let [result (p/commit-transition! store (:transition command))]
        (when (= :committed (:commit-status result)) (emit! (:observer env) id emissions))
        {:type :commit-result :result result})
      :execute-activity
      (let [{:keys [seq activity-name args timeout-ms retry-policy attempt-state]}
            (get-in command [:effect :suspension])]
        (-> (execution/run-attempt (:executor env) activity-name args timeout-ms retry-policy
                                   (:observer env) id seq attempt-state)
            (prom/then #(hash-map :type :effect-result
                                  :result {:outcome % :now-ms (clock/now-ms)}))))
      :execute-async
      (-> (run-async! env id (:effect command))
          (prom/then #(hash-map :type :effect-result :result %)))
      :load-close-tree {:type :close-tree-loaded :tree (p/load-close-tree store id)}
      :return nil)))

(defn- trace-entry [op before after input]
  {:op op :workflow-id (:workflow-id after)
   :from (:phase before) :to (:phase after) :input (:type input)
   :commit-status (get-in input [:result :commit-status])})

(defn step!
  "Execute at most one command. Concurrent clicks cannot queue additional steps."
  [session]
  (if-not (:can-step? (snapshot session))
    (prom/resolved nil)
    (let [{:keys [active generation] :as env} @session
          current? #(and (= generation (:generation @session)) (not (:disposed? @session)))]
      (swap! session assoc :busy? true)
      (-> (prom/resolved nil)
          (prom/then
            (fn [_]
              (when (current?)
                (if active
                  (command! env active)
                  (when-let [claim (first (p/claim-runnable! (:store env) owner-id 1 (clock/now-ms)))]
                    {:claim claim})))))
          (prom/then
            (fn [input]
              (when (current?)
                (if active
                  (let [machine (:machine active)
                        returning? (= :return (get-in active [:command :op]))
                        response (if returning? active (fsm/step machine input))]
                    (when (and returning? (= :interrupted (get-in active [:command :value :status])))
                      (p/requeue-running! (:store env) (:workflow-id machine) owner-id))
                    (swap! session
                      #(-> % (assoc :active (when-not returning? response) :last response)
                           (update :trace conj (trace-entry (get-in active [:command :op])
                                                           machine (:machine response) input)))))
                  (when-let [claim (:claim input)]
                    (swap! (:positions env) dissoc (:workflow-id claim))
                    (let [response (fsm/step (fsm/start (assoc claim :owner-id owner-id)) {:type :begin})]
                      (swap! session
                        #(-> % (assoc :active response :last response)
                             (update :trace conj (trace-entry :claim nil (:machine response) nil))))))))))
          (prom/catch (fn [e]
                        (when (current?) (swap! session assoc :fault (ex-message e)))))
          (prom/finally #(when (current?) (swap! session assoc :busy? false)))))))

(defn signal! [session workflow-id]
  (when-not (or (:disposed? @session) (:busy? @session))
    (wf/send-signal (:store @session) workflow-id "approve" {:approved true})))

(defn cancel! [session workflow-id]
  (when-not (or (:disposed? @session) (:busy? @session))
    (wf/cancel-workflow (:store @session) workflow-id)))

(defn restart!
  "Drop the drive, not the store. Uncommitted side effects may run again."
  [session]
  (when-not (or (:disposed? @session) (:busy? @session))
    (let [{:keys [store registry calls executor positions]} @session]
      (p/shutdown-executor executor 0)
      (reset! positions {})
      (p/recover-running! store owner-id)
      (swap! session #(-> % (update :generation inc) (update :restarts inc)
                          (assoc :active nil :last nil :fault nil
                                 :executor (counted-executor registry calls))
                          (update :trace conj {:op :restart :workflow-id root-id}))))))

(defn dispose! [session]
  (let [{:keys [executor]} @session]
    (swap! session #(-> % (assoc :disposed? true :busy? false) (update :generation inc)))
    (p/shutdown-executor executor 0)))
