(ns intemporal.tests.debug-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [intemporal.core :as wf]
            [intemporal.debug.runtime :as debug]
            [intemporal.debug.scenarios :as scenarios]
            [intemporal.internal.activity :as activity]
            [intemporal.protocol :as p]
            [promesa.core :as prom])
  (:require-macros [intemporal.debug.source :refer [scenario-sources]]))

(def ^:private source-code (scenario-sources))

(defn- highlighted-code [model]
  (let [lines (str/split-lines (get-in source-code [:all :text]))]
    (mapv #(nth lines (dec %)) (get-in model [:location :lines]))))

(def ^:private max-steps 800)

(defn- history [session]
  (-> (debug/snapshot session) :workflows first :history))

(defn- events-of [session type]
  (filter #(= type (:event-type %)) (history session)))

(defn- drive-until
  ([session pred] (drive-until session pred max-steps))
  ([session pred remaining]
   (let [model (debug/snapshot session)]
     (cond
       (:fault model) (prom/rejected (ex-info (:fault model) {}))
       (pred model) (prom/resolved model)
       (zero? remaining) (prom/rejected (ex-info "Debugger did not reach checkpoint" {:model model}))
       (:can-step? model) (-> (debug/step! session)
                             (prom/then #(drive-until session pred (dec remaining))))
       (:wait-ms model) (-> (prom/delay (inc (:wait-ms model)))
                           (prom/then #(drive-until session pred (dec remaining))))
       :else (prom/rejected (ex-info "Unexpected indefinite wait" {:model model}))))))

(defn- parked? [model]
  (and (not (:active model)) (not (:can-step? model)) (not (:finished? model))))

(defn- run-test! [done config f]
  (let [session (debug/create (if (keyword? config) (scenarios/create config) config))]
    (-> (prom/resolved nil)
        (prom/then #(f session))
        (prom/catch #(is false (str "Unexpected error: " %)))
        (prom/finally #(do (debug/dispose! session) (done))))))

(deftest one-command-per-click
  (async done
    (run-test! done :recovery
      (fn [s]
        (is (= [:workflow-started] (map :event-type (history s))))
        (prom/let [_ (debug/step! s)
                   _ (debug/step! s)
                   _ (debug/step! s)]
          (is (= [:claim :load-snapshot :invoke-replay]
                 (map :op (:trace (debug/snapshot s)))))
          (is (= :commit-transition (:next-op (debug/snapshot s))))
          (is (empty? (:calls (debug/snapshot s))))
          (is (= 1 (count (history s))))
          (prom/let [_ (debug/step! s)
                     _ (prom/all [(debug/step! s) (debug/step! s)])]
            (is (= 1 (count (:calls (debug/snapshot s)))))
            (is (= :commit-transition (:next-op (debug/snapshot s))))
            (is (empty? (events-of s :activity-completed)))
            (let [before (debug/snapshot s)]
              (prom/let [_ (prom/delay 30)]
                (is (= before (debug/snapshot s)))
                (prom/let [_ (debug/step! s)]
                  (is (= 1 (count (events-of s :activity-completed)))))))))))))

(deftest signal-and-restart
  (async done
    (run-test! done :recovery
      (fn [s]
        (prom/let [_ (drive-until s #(seq (events-of s :activity-completed)))]
          (let [before (history s)]
            (debug/restart! s)
            (is (= before (history s)))
            (prom/let [_ (drive-until s parked?)]
              (is (= 1 (count (:calls (debug/snapshot s)))))
              (debug/signal! s "root")
              (is (= before (history s)) "Signal delivery alone does not replay")
              (prom/let [result (drive-until s :finished?)]
                (is (= :completed (get-in result [:workflows 0 :status])))
                (is (= 2 (count (:calls result))))
                (is (= 1 (count (events-of s :signal-received))))))))))))

(deftest source-follows-workflow
  (async done
    (run-test! done :recovery
      (fn [s]
        (is (empty? (get-in (debug/snapshot s) [:location :lines])))
        (prom/let [effect (drive-until s #(= :execute-activity (:next-op %)))
                   _ (debug/step! s)]
          (is (str/includes? (first (highlighted-code effect)) "durable-booking"))
          (is (= (:location effect) (:location (debug/snapshot s))) "Outcome commit keeps the call site")
          (prom/let [waiting (drive-until s parked?)]
            (is (str/includes? (first (highlighted-code waiting)) "wait-for-signal"))
            (debug/restart! s)
            (is (empty? (get-in (debug/snapshot s) [:location :lines])))
            (debug/signal! s "root")
            (prom/let [resumed (drive-until s #(= :execute-activity (:next-op %)))]
              (is (str/includes? (first (highlighted-code resumed)) "after-restart")))))))))

(deftest source-follows-async-child
  (async done
    (run-test! done :showcase
      (fn [s]
        (prom/let [batch (drive-until s #(= :execute-async (:next-op %)))]
          (is (= 2 (count (highlighted-code batch))))
          (is (some #(str/includes? % "stock") (highlighted-code batch)))
          (is (some #(str/includes? % "shipping") (highlighted-code batch)))
          (prom/let [child (drive-until s #(and (not= "root" (get-in % [:location :workflow-id]))
                                              (= :execute-activity (:next-op %))))]
            (is (= "root/child-8" (get-in child [:location :workflow-id])))
            (is (str/includes? (first (highlighted-code child)) "(wf/stub #'inspect) item"))))))))

(deftest source-follows-compensation
  (async done
    (run-test! done :failure
      (fn [s]
        (let [undo? #(and (= :execute-activity (:next-op %))
                          (str/ends-with? (get-in % [:active :command :effect :suspension :activity-name]) "/release"))]
          (prom/let [flight (drive-until s undo?)
                     _ (debug/step! s)
                     hotel (drive-until s undo?)]
            (is (str/includes? (first (highlighted-code flight)) "#(undo flight)"))
            (is (str/includes? (first (highlighted-code hotel)) "#(undo hotel)"))))))))

(deftest timers-need-another-step
  (async done
    (run-test! done :timeout
      (fn [s]
        (prom/let [_ (drive-until s parked?)]
          (let [before (history s)
                wait (:wait-ms (debug/snapshot s))]
            (is (pos? wait))
            (prom/let [_ (prom/delay (+ wait 20))]
              (is (= before (history s)))
              (is (:can-step? (debug/snapshot s)))
              (prom/let [_ (drive-until s :finished?)]
                (is (= false (:received (first (events-of s :signal-wait-completed)))))
                (is (= {:received false} (:result (last (history s)))))))))))))

(deftest retries-and-compensation
  (async done
    (run-test! done :failure
      (fn [s]
        (prom/let [_ (drive-until s #(seq (events-of s :activity-attempt-failed)))]
          (let [attempt (first (events-of s :activity-attempt-failed))]
            (is (= 1 (:attempts attempt)))
            (is (:will-retry attempt))
            (debug/restart! s)
            (prom/let [result (drive-until s :finished?)]
              (is (= [1 2] (map :attempts (events-of s :activity-attempt-failed))))
              (is (= :failed (get-in result [:workflows 0 :status])))
              (is (= [[{:reserved "flight"}] [{:reserved "hotel"}]]
                     (map :args (filter #(str/ends-with? (:activity %) "/release") (:calls result)))))
              (is (= 6 (count (:calls result)))))))))))

(deftest child-close-policies
  (async done
    (run-test! done :cancellation
      (fn [s]
        (prom/let [parked (drive-until s parked?)]
          (is (= 4 (count (:workflows parked))))
          (is (every? #(= :waiting (:run-state %)) (:workflows parked)))
          (debug/cancel! s "root")
          (prom/let [closed (drive-until s parked?)]
            (is (= [:cancelled :terminated :cancelled :running] (map :status (:workflows closed))))
            (let [abandoned (last (:workflows closed))]
              (debug/signal! s (:workflow-id abandoned))
              (prom/let [result (drive-until s :finished?)]
                (is (= :completed (:status (last (:workflows result)))))))))))))

(defn- normalized [history]
  ;; Deadlines and durations vary by interpreter speed; operation order and data must agree.
  (walk/postwalk
    #(if (map? %) (apply dissoc % [:timestamp :duration :duration-ms :retry-at :fire-at :deadline
                                   :max-iterations :signal-id :stack-trace]) %)
    history))

(defn- normal-run [config]
  (let [{:keys [id workflow args protocols activities]}
        (if (keyword? config) (scenarios/create config) config)
        engine (wf/start-engine :owner-id "debug-parity" :protocols protocols)]
    (doseq [[var f] activities]
      (activity/register-activity! (:registry engine) f :name (str (symbol var))))
    (wf/submit-workflow engine workflow args :workflow-id "root")
    (when (= id :showcase)
      (wf/send-signal (:store engine) "root" "approve" {:approved true}))
    (-> (wf/await-workflow engine "root")
        (prom/then
          (fn [_]
            (loop [ids ["root"] histories []]
              (if-let [id (first ids)]
                (let [hist (p/load-history (:store engine) id)]
                  (recur (concat (rest ids)
                                 (keep :child-workflow-id
                                       (filter #(= :child-workflow-scheduled (:event-type %)) hist)))
                         (conj histories hist)))
                histories))))
        (prom/finally #(wf/shutdown-engine engine)))))

(deftest showcase-and-engine-parity
  (async done
    (run-test! done :showcase
      (fn [s]
        (debug/signal! s "root")
        (prom/let [result (drive-until s :finished?)
                   normal (normal-run :showcase)]
          (is (= 3 (count (:workflows result))))
          (is (= 1 (count (events-of s :join-any-completed))))
          (is (= 1 (count (events-of s :activity-attempt-failed))))
          (is (= (map normalized normal) (map #(normalized (:history %)) (:workflows result)))))))))

(deftest failure-engine-parity
  (async done
    (run-test! done :failure
      (fn [s]
        (prom/let [_ (drive-until s :finished?)
                   normal (normal-run :failure)]
          (is (= (normalized (first normal)) (normalized (history s)))))))))

(def ^:private batch-retry
  {:max-attempts 2 :backoff-ms 50 :max-backoff-ms 50
   :backoff-multiplier 1 :retryable-fn (constantly true)})

(defn- retry-task [] (throw (ex-info "Batch failure" {})))
(defn- good-task [] :ok)
(defn- batch-workflow []
  (let [retry (wf/stub #'retry-task :retry-policy batch-retry)
        good (wf/stub #'good-task)]
    (wf/join-all [(wf/async #(retry)) (wf/async #(good))])))

(deftest async-batch-and-retry
  (async done
    (let [attempts (atom 0)]
      (run-test! done
        {:workflow #'batch-workflow :args []
         :activities {#'retry-task #(if (= 1 (swap! attempts inc)) (retry-task) :retried)}}
        (fn [s]
          (prom/let [_ (drive-until s #(= :execute-async (:next-op %)))
                     _ (debug/step! s)]
            (is (= 2 (count (:calls (debug/snapshot s)))) "One command executes the batch")
            (is (empty? (events-of s :activity-completed)) "Outcomes await a separate commit")
            (prom/let [_ (debug/step! s)]
              (is (= 1 (count (events-of s :async-completed))))
              (is (= 1 (count (events-of s :activity-attempt-failed))))
              (debug/restart! s)
              (prom/let [result (drive-until s :finished?)]
                (is (= 3 (count (:calls result))))
                (is (= [:retried :ok] (:result (last (history s)))))
                (is (= 2 (count (events-of s :async-completed))))))))))))

(deftest async-failure-parity
  (async done
    (let [config {:workflow #'batch-workflow :args []}]
      (run-test! done config
        (fn [s]
          (prom/let [_ (drive-until s :finished?)
                     normal (normal-run config)]
            (is (= [1 2] (map :attempts (events-of s :activity-attempt-failed))))
            (is (= 1 (count (events-of s :async-failed))))
            (is (= (normalized (first normal)) (normalized (history s))))))))))

(deftest signal-races-with-park
  (async done
    (run-test! done :recovery
      (fn [s]
        (prom/let [_ (drive-until s #(= :park (get-in % [:active :command :transition :kind])))]
          (let [before (history s)]
            (debug/signal! s "root")
            (prom/let [_ (debug/step! s)]
              (is (= :wake-raced (:commit-status (last (:trace (debug/snapshot s))))))
              (is (= before (history s)))
              (prom/let [_ (drive-until s :finished?)]
                (is (= 1 (count (events-of s :signal-received))))))))))))

(defn- delayed-activity [] (prom/delay 40 :ok))
(defn- delayed-workflow [] ((wf/stub #'delayed-activity)))

(deftest reset-ignores-pending-result
  (async done
    (let [s (debug/create {:workflow #'delayed-workflow :args []})]
      (-> (drive-until s #(= :execute-activity (:next-op %)))
          (prom/then
            (fn [_]
              (let [pending (debug/step! s)]
                (prom/let [_ (prom/delay 5)]
                  (debug/dispose! s)
                  (let [old (history s)
                        fresh (debug/create (scenarios/create :recovery))]
                    (prom/let [_ pending]
                      (is (= old (history s)))
                      (is (= 1 (count (history fresh))))
                      (is (empty? (:calls (debug/snapshot fresh))))
                      (debug/dispose! fresh)))))))
          (prom/catch #(is false (str %)))
          (prom/finally #(do (debug/dispose! s) (done)))))))
