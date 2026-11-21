(ns intemporal.debug.scenarios
  (:require [intemporal.core :as wf]
            [intemporal.debug.location])
  (:require-macros [intemporal.core :refer [stub-protocol]]
                   [intemporal.debug.source :refer [defn-workflow]]))

(def ^:private wait-ms 600)
(def ^:private retry-policy
  {:max-attempts 2 :backoff-ms wait-ms :max-backoff-ms wait-ms
   :backoff-multiplier 1 :retryable-fn (constantly true)})

(defprotocol ^:private Catalog
  (lookup [this item]))

(defn- reserve [item] {:reserved item})
(defn- release [item] {:released item})
(defn- inspect [item] {:checked item})
(defn- unstable [_] (throw (ex-info "Temporary service failure" {})))
(defn- decline [_] (throw (ex-info "Payment declined" {})))

(defn-workflow ^:private child [item]
  (wf/sleep wait-ms)
  ((wf/stub #'inspect) item))

(defn-workflow ^:private showcase []
  (let [item (lookup (stub-protocol Catalog) "order-42")
        reserved ((wf/stub #'reserve) item)
        retried ((wf/stub #'unstable :retry-policy retry-policy) item)
        check (wf/stub #'inspect)
        handles [(wf/async #(check "stock"))
                 (wf/async #(check "shipping"))]
        first-result (wf/join-any handles)
        checks (wf/join-all handles)
        sync-child (wf/run-child-workflow #'child ["receipt"])
        async-child (wf/run-child-workflow-async #'child ["audit"])
        child-result (wf/join async-child)]
    (wf/sleep wait-ms)
    {:reserved reserved :retried retried :first first-result :checks checks
     :receipt sync-child :audit child-result
     :approval (wf/wait-for-signal "approve")}))

(defn-workflow ^:private signal-timeout []
  (wf/wait-for-signal-with-timeout "approve" wait-ms))

(defn-workflow ^:private failure []
  (let [s (wf/saga)
        book (wf/stub #'reserve)
        undo (wf/stub #'release)]
    ;; Rebuild the saga during replay; only real failures trigger rollback.
    (try
      (let [hotel (book "hotel")
            _ (wf/add-compensation s #(undo hotel))
            flight (book "flight")
            _ (wf/add-compensation s #(undo flight))]
        ((wf/stub #'decline :retry-policy retry-policy) "payment"))
      (catch :default e
        (when (wf/suspension? e) (throw e))
        (wf/compensate s)
        (throw e)))))

(defn-workflow ^:private waiting-child [policy]
  ((wf/stub #'reserve) policy)
  (wf/wait-for-signal "approve")
  ((wf/stub #'inspect) policy))

(defn-workflow ^:private cancellation []
  (wf/run-child-workflow-async #'waiting-child ["terminate"]
                               :parent-close-policy :terminate)
  (wf/run-child-workflow-async #'waiting-child ["cascade-cancel"]
                               :parent-close-policy :cascade-cancel)
  (wf/run-child-workflow-detached #'waiting-child ["abandon"]
                                  :parent-close-policy :abandon)
  (wf/wait-for-signal "approve"))

(defn-workflow ^:private recovery []
  (let [reservation ((wf/stub #'reserve) "durable-booking")]
    (wf/wait-for-signal "approve")
    {:reservation reservation :check ((wf/stub #'inspect) "after-restart")}))

(def catalog
  [{:id :showcase :label "Showcase"
    :hint "Step through activities, a retry, async joins, children and timers. Send approval when waiting."
    :features [:protocol :activity :retry :async :join-any :child :timer :signal]}
   {:id :timeout :label "Signal timeout"
    :hint "Step until parked, let the deadline pass, then step again without sending approval."
    :features [:signal-timeout]}
   {:id :failure :label "Failure and compensation"
    :hint "Two payment attempts fail. Compensation releases the flight, then the hotel."
    :features [:retry :compensation :failed]}
   {:id :cancellation :label "Cancellation and close policies"
    :hint "Step until all four workflows wait, then cancel root. Approve the abandoned child to finish it."
    :features [:child :cancelled :terminated :abandon]}
   {:id :recovery :label "Recovery"
    :hint "After reserve is committed, restart. Step through replay: reserve stays at one execution. Then approve."
    :features [:activity :restart :signal]}])

(defn create
  "Fresh scenario dependencies; counters belong to this run, including restarts."
  [id]
  (let [attempts (atom 0)]
    (merge (some #(when (= id (:id %)) %) catalog)
           {:workflow (case id
                        :showcase #'showcase :timeout #'signal-timeout
                        :failure #'failure :cancellation #'cancellation
                        :recovery #'recovery)
            :args []
            :protocols {Catalog (reify Catalog (lookup [_ item] item))}
            :activities {#'unstable (fn [item]
                                     (if (= 1 (swap! attempts inc))
                                       (unstable item)
                                       {:retried item}))}})))
