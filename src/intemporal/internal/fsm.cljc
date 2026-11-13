(ns intemporal.internal.fsm
  "The pure control plane for a claimed workflow drive.

  This namespace deliberately has no dependency on the store, runtime, clock,
  workflow registry, observer, or platform APIs.  `step` is a reducer: callers
  provide an input value and interpret the one returned command before feeding
  its normalized result back to the reducer.  Keeping that boundary explicit is
  what lets the JVM and CLJS interpreters share workflow lifecycle semantics.

  Adapters supply replay outcomes, serialized errors, and clock readings. The
  reducer plans suspensions, async batches, and activity-result transitions.
  It enforces snapshot -> replay -> pre-effect commit -> effect -> outcome
  commit; only adapters invoke user code or access live resources.

  See the [Mermaid state diagram](../../../doc/fsm2.mermaid) for the complete
  phase and command flow.")

(def terminal-statuses #{:completed :failed :cancelled :terminated})

(defn terminal-status?
  [status]
  (contains? terminal-statuses status))

(defn- history-event
  [history event-type seq]
  (some #(when (and (= event-type (:event-type %)) (= seq (:seq %))) %) history))

(defn- signal-envelope
  [snapshot signal-name]
  (first (get-in snapshot [:signals signal-name])))

(defn- consume-descriptor
  [signal-name envelope]
  {:signal-name signal-name
   :queue-id (:queue-id envelope)
   :signal-id (or (:signal-id envelope) (:id envelope))})

(defn- signal-payload
  [envelope]
  (if (contains? envelope :payload) (:payload envelope) envelope))

(defn suspension-plan
  "Return the snapshot-only plan for a non-effect suspension, or nil.

   Timers, signals, and joins need no executor call.  Keeping their decision in
   the reducer layer means the interpreter merely commits the returned
   transition; it never peeks at a live inbox or history after replay. Activity
   suspensions emit an effect description; async batching is planned from the
   replay snapshot by the shared adapter before the next reducer step.

   `claim` supplies :workflow-id and :owner-id, `snapshot` is the exact replay
   snapshot, and `now-ms` is interpreter input.  The return includes optional
   best-effort observer emissions, which callers deliver only after a successful
   commit."
  [{:keys [workflow-id owner-id]} snapshot now-ms suspension-type
   suspension-data pending-events]
  (let [base {:workflow-id workflow-id
              :owner-id owner-id
              :events (vec pending-events)}
        park (fn [reason next-run-at]
               {:kind :park
                :reason reason
                :transition (assoc base
                                   :kind :park
                                   :expected-wake-version (:wake-version snapshot)
                                   :next-run-at next-run-at)})
        continue (fn
                   ([events] {:kind :continue
                              :transition (assoc base :kind :continue :events (vec events))})
                   ([events consumes] {:kind :continue
                                       :transition (assoc base :kind :continue
                                                          :events (vec events)
                                                          :consume-signals consumes)}))
        plan (case suspension-type
               :timer
               (let [{:keys [seq fire-at]} suspension-data]
                 (if (>= now-ms fire-at)
                   (assoc (continue (conj (vec pending-events)
                                          {:event-type :timer-fired :seq seq :timestamp now-ms}))
                          :emissions [{:event :timer-fired :seq seq}])
                   (park :timer fire-at)))

               :wait-signal
               (let [{:keys [seq signal-name]} suspension-data]
                 (if-let [envelope (signal-envelope snapshot signal-name)]
                   (assoc (continue
                            (conj (vec pending-events)
                                  {:event-type :signal-received
                                   :seq seq
                                   :signal-name signal-name
                                   :signal-id (or (:signal-id envelope) (:id envelope))
                                   :payload (signal-payload envelope)
                                   :timestamp now-ms})
                            [(consume-descriptor signal-name envelope)])
                          :emissions [{:event :signal-received
                                       :signal-name signal-name
                                       :payload (signal-payload envelope)}])
                   (park :signal nil)))

               :wait-signal-timeout
               (let [{:keys [seq signal-name deadline]} suspension-data]
                 (if-let [envelope (signal-envelope snapshot signal-name)]
                   (assoc (continue
                            (conj (vec pending-events)
                                  {:event-type :signal-wait-completed
                                   :seq seq
                                   :received true
                                   :signal-name signal-name
                                   :payload (signal-payload envelope)
                                   :timestamp now-ms})
                            [(consume-descriptor signal-name envelope)])
                          :emissions [{:event :signal-received
                                       :signal-name signal-name
                                       :payload (signal-payload envelope)}])
                   (if (>= now-ms deadline)
                     (continue (conj (vec pending-events)
                                     {:event-type :signal-wait-completed
                                      :seq seq
                                      :received false
                                      :signal-name signal-name
                                      :timestamp now-ms}))
                     (park :signal-timeout deadline))))

               :join-pending
               (let [{:keys [handle-seq]} suspension-data
                     history (:history snapshot)]
                 (if (or (history-event history :async-completed handle-seq)
                         (history-event history :async-failed handle-seq))
                   (continue pending-events)
                   (park :async nil)))

               :join-any-pending
               (let [{:keys [handle-seqs]} suspension-data
                     history (:history snapshot)]
                 (if (or (some #(history-event history :async-completed %) handle-seqs)
                         (every? #(history-event history :async-failed %) handle-seqs))
                   (continue pending-events)
                   (park :async nil)))

               :activity
               (let [{:keys [seq activity-name attempt-state]} suspension-data
                     retry-at (:retry-at attempt-state)]
                 (cond
                   ;; A recorded retry deadline owns the suspension until it is due.
                   (and (:will-retry attempt-state) (> retry-at now-ms))
                   (park :retry retry-at)

                   ;; The last durable attempt declined a further retry. Reconstruct the
                   ;; activity failure without executing user code again.
                   (and attempt-state (not (:will-retry attempt-state)))
                   (continue
                     (conj (vec pending-events)
                           {:event-type :activity-failed
                            :seq seq
                            :activity-name activity-name
                            :error (:error attempt-state)
                            :attempts (:attempts attempt-state)
                            :timestamp now-ms}))

                   :else
                   {:kind :effect
                    :pre-transition (assoc base :kind :continue)
                    :effect {:kind :activity
                             :suspension suspension-data}}))

               nil)]
    (cond-> plan
      plan (update :emissions (fnil conj [])
                   {:event :workflow-suspended :suspension-type suspension-type})
      (= :continue (:kind plan))
      (update :emissions (fnil conj []) {:event :workflow-resumed}))))

(defn- terminal-event
  [status seq now-ms payload]
  (cond-> {:event-type (case status
                         :completed :workflow-completed
                         :failed :workflow-failed
                         :cancelled :workflow-cancelled)
           :seq seq
           :timestamp now-ms}
    (= :completed status) (assoc :result payload)
    (not= :completed status) (assoc :error payload)))

(defn- parent-notification
  [snapshot status workflow-id now-ms payload]
  (when-let [{parent-id :workflow-id parent-seq :seq} (:parent snapshot)]
    {:workflow-id parent-id
     :events [(cond-> {:event-type (if (= :completed status)
                                     :child-workflow-completed
                                     :child-workflow-failed)
                       :seq parent-seq
                       :child-workflow-id workflow-id
                       :timestamp now-ms}
                (= :completed status) (assoc :result payload)
                (not= :completed status) (assoc :error payload))
              (cond-> {:event-type (if (= :completed status)
                                     :async-completed
                                     :async-failed)
                       :seq parent-seq
                       :last-seq parent-seq
                       :timestamp now-ms}
                (= :completed status) (assoc :result payload)
                (not= :completed status) (assoc :error payload))]}))

(defn- close-actions
  "Select the complete non-abandoned descendant closure for a root terminal.

   The returned action ordering is deterministic preorder from the close tree.
   Every visited, active descendant contributes its revision, so one commit can
   reject any concurrently changed relationship or child state before exposing
   the root terminal event."
  [tree now-ms]
  (letfn [(walk [node]
            (mapcat
              (fn [child]
                (let [{:keys [workflow-id status policy next-terminal-seq revision]} child]
                  (cond
                    (= :abandon policy) []
                    (terminal-status? status) []
                    :else
                    (let [action (case policy
                                   :cascade-cancel
                                   {:op :cancel :workflow-id workflow-id}

                                   :terminate
                                   {:op :terminate
                                    :workflow-id workflow-id
                                    :terminal-status :terminated
                                    :events [{:event-type :workflow-terminated
                                              :seq next-terminal-seq
                                              :workflow-id workflow-id
                                              :timestamp now-ms}]}

                                   ;; The store creation contract validates this
                                   ;; policy. Treat a malformed tree as a no-op
                                   ;; rather than accidentally cascading it.
                                   nil)]
                      (if action
                        (into [(assoc action :revision revision)] (walk child))
                        [])))))
              (:children node)))]
    (vec (walk tree))))

(defn terminal-plan
  "Build the complete atomic terminal transition from immutable snapshots.

   `tree` comes from `IFsmStore/load-close-tree`; no store or clock is read
   here.  The caller passes a serialized `payload` (result for completion,
   error map otherwise).  The plan carries observer-independent close actions;
   interpreters can finish spans or send notifications only after its commit.
   "
  [{:keys [workflow-id owner-id]} snapshot tree now-ms status pending-events payload]
  (let [actions (close-actions tree now-ms)
        revisions (into {workflow-id (:revision tree)}
                        (map (juxt :workflow-id :revision) actions))]
    {:kind :terminal
     :result (cond-> {:status status :workflow-id workflow-id}
               (= :completed status) (assoc :result payload)
               (not= :completed status) (assoc :error payload))
     :emissions [{:event :workflow-terminal
                  :status status
                  :workflow-id workflow-id
                  :payload payload
                  :close-actions (mapv #(dissoc % :revision) actions)}]
     :close-actions (mapv #(dissoc % :revision) actions)
     :transition (cond-> {:workflow-id workflow-id
                          :owner-id owner-id
                          :kind :terminal
                          :events (conj (vec pending-events)
                                        (terminal-event status (:next-terminal-seq tree)
                                                        now-ms payload))
                          :terminal-status status
                          :expected-related-revisions revisions
                          :close-actions (mapv #(dissoc % :revision) actions)}
                   (parent-notification snapshot status workflow-id now-ms payload)
                   (assoc :parent-notification
                          (parent-notification snapshot status workflow-id now-ms payload)))}))

(defn start
  "Create a machine for one claim. `claim` must include :workflow-id,
  :owner-id, and the wake-version observed by the claim operation.  No command
  is emitted until `(step machine {:type :begin})`, which makes construction
  side-effect free and convenient to test."
  [{:keys [workflow-id owner-id wake-version] :as claim}]
  (when-not (and workflow-id owner-id (number? wake-version))
    (throw (ex-info "An FSM claim requires workflow-id, owner-id, and wake-version"
                    {:claim claim})))
  {:phase :load-snapshot
   :workflow-id workflow-id
   :owner-id owner-id
   :iterations 0})

(defn done?
  "True when the FSM has produced its final drive result."
  [machine]
  (= :done (:phase machine)))

(defn- response
  ([machine command] (response machine command []))
  ([machine command emissions]
   {:machine machine :command command :emissions (vec emissions)}))

(defn- drive-state
  "Keep claim identity and replay budget; discard the previous pass's payloads."
  [machine]
  (select-keys machine [:workflow-id :owner-id :iterations]))

(defn- reload
  [machine]
  (response (assoc (drive-state machine) :phase :load-snapshot)
            {:op :load-snapshot :workflow-id (:workflow-id machine)}))

(defn- finish
  [machine value]
  (response (assoc (drive-state machine) :phase :done :result value)
            {:op :return :value value}))

(defn- replay-command
  [machine snapshot]
  (response (assoc machine :phase :replay :snapshot snapshot)
            {:op :invoke-replay
             :workflow-id (:workflow-id machine)
             :snapshot snapshot}))

(defn- commit-command
  "Store the successful continuation as data; all commits share failure handling."
  [machine transition after-commit emissions]
  (response (assoc machine :phase :commit :after-commit after-commit)
            {:op :commit-transition :transition transition}
            emissions))

(defn- effect-command
  [machine effect]
  (let [op (case (:kind effect)
             :activity :execute-activity
             :async :execute-async
             (throw (ex-info "Unknown FSM effect" {:effect effect})))]
    (response (assoc machine :phase :effect :effect effect)
              {:op op
               :workflow-id (:workflow-id machine)
               :effect effect})))

(defn- interrupted-result
  [machine]
  {:status :interrupted :workflow-id (:workflow-id machine)})

(defn- run-plan
  "Dispatch a reducer-owned plan, preserving commit-before-effect ordering."
  [machine plan]
  (case (:kind plan)
    :continue
    (commit-command machine (:transition plan)
                    (cond-> {:op :reload}
                      (seq (get-in plan [:transition :create-workflows]))
                      (assoc :creates? true))
                    (:emissions plan))

    :park
    (commit-command machine (:transition plan)
                    {:op :return :value {:status :parked :workflow-id (:workflow-id machine)}}
                    (:emissions plan))

    :effect
    (commit-command machine (:pre-transition plan)
                    {:op :effect :effect (:effect plan)} (:emissions plan))

    :terminal
    (response (assoc machine :phase :load-close-tree :terminal-input (:terminal-input plan))
              {:op :load-close-tree :workflow-id (:workflow-id machine)})

    :return
    (finish machine (:result plan))

    (throw (ex-info "Unknown replay plan" {:plan plan}))))

(defn- terminal-replay
  [status pending-events payload]
  {:kind :terminal
   :terminal-input {:status status :pending-events pending-events :payload payload}})

(defn- commit-result
  [machine result]
  (let [{:keys [op value effect creates?] :as after-commit} (:after-commit machine)
        machine (dissoc machine :after-commit)]
    (case (:commit-status result)
      :committed
      (case op
        :reload (reload machine)
        :effect (effect-command machine effect)
        :return (finish machine value)
        (throw (ex-info "Unknown commit continuation" {:after-commit after-commit})))

      (:conflict :wake-raced)
      (reload machine)

      (:not-owner :not-running :terminal)
      (finish machine (interrupted-result machine))

      :creation-conflict
      (if creates?
        (run-plan machine
                  (terminal-replay :failed []
                                   {:type "intemporal/ChildIdConflict"
                                    :message "Child workflow ID belongs to another creation"
                                    :data {:error/type :intemporal/child-id-conflict
                                           :workflow-id (:workflow-id machine)}}))
        (throw (ex-info "Creation conflict without child creation" {:result result})))

      (throw (ex-info "Unknown FSM commit result" {:result result})))))

(defn- retry-pending?
  [attempt now-ms]
  (and (:will-retry attempt) (:retry-at attempt) (> (:retry-at attempt) now-ms)))

(defn- replay-plan
  "Plan replay output using only the supplied snapshot and time."
  [machine {:keys [status result error pending-events pending-creations pending-asyncs
                   suspension-type suspension-data]}]
  (let [{:keys [snapshot now-ms]} machine
        base (assoc (select-keys machine [:workflow-id :owner-id])
                    :kind :continue :events (vec pending-events))
        suspension #(suspension-plan (select-keys machine [:workflow-id :owner-id])
                                     snapshot now-ms suspension-type suspension-data
                                     pending-events)]
    (cond
      (seq pending-creations)
      {:kind :continue :transition (assoc base :create-workflows pending-creations)}

      (seq pending-asyncs)
      (let [{spent true eligible false}
            (group-by #(boolean (and (:attempt-state %)
                                     (not (get-in % [:attempt-state :will-retry]))))
                      pending-asyncs)
            drain? (= :completed status)
            runnable (vec (if drain? eligible
                            (remove #(retry-pending? (:attempt-state %) now-ms) eligible)))]
        (if (seq (concat spent runnable))
          {:kind :effect
           :pre-transition base
           :effect {:kind :async :spent (vec spent) :runnable runnable :drain? drain?}}
          (when (= :suspended status)
            (when-let [plan (suspension)]
              (if (and (= :park (:kind plan)) (= :async (:reason plan)))
                (assoc-in plan [:transition :next-run-at]
                          (reduce min (map #(get-in % [:attempt-state :retry-at]) eligible)))
                plan)))))

      (= :completed status)
      (terminal-replay :completed pending-events result)

      (= :cancelled status)
      (terminal-replay :cancelled pending-events
                       {:type #?(:clj "clojure.lang.ExceptionInfo" :cljs "cljs.core/ExceptionInfo")
                        :message "Workflow cancelled"
                        :data {:workflow-id (:workflow-id machine)}})

      (= :failed status)
      (terminal-replay :failed pending-events error)

      (= :interrupted status)
      {:kind :return :result (interrupted-result machine)}

      (= :suspended status) (suspension)
      :else nil)))

(defn- activity-outcome
  "Commit the attempt before parking; a wake race must never discard an effect."
  [machine {:keys [outcome now-ms]}]
  (let [{:keys [seq activity-name]} (get-in machine [:effect :suspension])
        retry? (= :retry-scheduled (:status outcome))
        success? (= :success (:status outcome))
        event (cond-> {:event-type (if success? :activity-completed :activity-failed)
                       :seq seq :activity-name activity-name
                       :duration-ms (:duration outcome) :attempts (:attempts outcome)
                       :timestamp now-ms}
                success? (assoc :result (:result outcome))
                (not success?) (assoc :error (:error outcome)))
        events (cond-> []
                 (:attempt-event outcome) (conj (:attempt-event outcome))
                 (not retry?) (conj event))]
    {:transition (assoc (select-keys machine [:workflow-id :owner-id])
                        :kind :continue :events events)
     :emissions (when retry? [{:event :retry-parked :seq seq :retry-at (:retry-at outcome)}])}))

(def ^:private active-phases
  #{:load-snapshot :replay :commit :effect :load-close-tree})

(defn step
  "Reduce a machine with one interpreter input, emitting a command as data.

  Replay, store, executor, and clock access remain in the interpreter.
  Commit conflicts reload and replan; ownership loss interrupts the drive."
  [machine {:keys [type] :as input}]
  (when-not (map? machine)
    (throw (ex-info "FSM machine must be a map" {:machine machine})))
  (let [phase (:phase machine)]
    (cond
      (= :done phase)
      (response machine {:op :return :value (:result machine)})

      (not (contains? active-phases phase))
      (throw (ex-info "Unknown FSM phase" {:machine machine :input input}))

      ;; Every active phase accepts shutdown; done keeps its original result.
      (= :shutdown type)
      (finish machine (interrupted-result machine))

      :else
      (case [phase type]
        [:load-snapshot :begin]
        (reload machine)

        [:load-snapshot :snapshot-loaded]
        (let [snapshot (:snapshot input)]
          (cond
            (nil? snapshot)
            (finish machine {:status :not-found :workflow-id (:workflow-id machine)})

            (terminal-status? (:status snapshot))
            (finish machine {:status (:status snapshot)
                             :workflow-id (:workflow-id machine)
                             :snapshot snapshot})

            :else
            (replay-command machine snapshot)))

        [:replay :replay-returned]
        (let [machine (-> machine (update :iterations inc)
                          (assoc :now-ms (:now-ms input)))
              replay (:replay input)]
          (if-let [plan (replay-plan machine replay)]
            (run-plan machine plan)
            (throw (ex-info "Unknown replay result" {:replay replay}))))

        [:commit :commit-result]
        (commit-result machine (:result input))

        [:effect :effect-result]
        (let [result (:result input)
              {:keys [transition emissions]}
              (if (:outcome result) (activity-outcome machine result) result)]
          (if transition
            (commit-command (dissoc machine :effect) transition {:op :reload} emissions)
            (throw (ex-info "Effect result needs an outcome or transition" {:result result}))))

        [:effect :interrupted]
        (finish machine (interrupted-result machine))

        [:load-close-tree :close-tree-loaded]
        (let [{:keys [status pending-events payload]} (:terminal-input machine)
              plan (terminal-plan (select-keys machine [:workflow-id :owner-id])
                                  (:snapshot machine) (:tree input) (:now-ms machine)
                                  status pending-events payload)]
          (commit-command (dissoc machine :terminal-input) (:transition plan)
                          {:op :return :value (:result plan)} (:emissions plan)))

        (throw (ex-info "Unexpected FSM input" {:phase phase :input input}))))))
