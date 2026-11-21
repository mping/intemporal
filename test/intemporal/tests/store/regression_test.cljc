(ns intemporal.tests.store.regression-test
  (:require
   [clojure.spec.alpha :as s]
   [intemporal.protocol :as p]
   [intemporal.spec :as spec]
   [intemporal.store :as store]
   [intemporal.store.cache :as cache]
   #?(:clj [clojure.test :refer [deftest is testing]]
      :cljs [cljs.test :refer-macros [deftest is testing]])))

(defn- creation [id owner]
  {:workflow-id id :owner-id owner
   :started-event {:event-type :workflow-started :seq -1 :workflow-id id
                   :workflow-fn-name "regression/workflow" :args []}})

(defn- finish! [st id owner extra]
  (p/commit-transition! st
    (merge {:workflow-id id :owner-id owner :kind :terminal
            :terminal-status :completed
            :expected-related-revisions {id (:revision (p/load-workflow-state st id))}
            :events [{:event-type :workflow-completed :seq 10 :result :done}]}
           extra)))

(defn run-store-tests
  "Regressions shared by memory, JDBC and FDB."
  [st]
  (let [owner (str "regression-" (random-uuid))
        id (str owner "/missing")
        parent (str owner "/parent")
        child (str owner "/child")]
    (testing "a missing requeue must not reserve the workflow ID"
      (is (false? (p/requeue-running! st id owner)))
      (is (= :created (:create-status (p/create-workflow! st (creation id owner)))))
      (is (some? (p/load-snapshot st id))))

    (testing "cancellation is visible and idempotent"
      (is (= :requested (:cancel-status (p/request-cancel! st id))))
      (is (= :cancelled (p/get-workflow-status st id)))
      (let [before (p/load-snapshot st id)]
        (is (= :already-requested (:cancel-status (p/request-cancel! st id))))
        (is (= before (p/load-snapshot st id)))))

    (testing "abandoned child completion cannot change a terminal parent"
      (p/create-workflow! st (creation parent owner))
      (p/create-workflow! st (assoc (creation child owner)
                                   :parent {:workflow-id parent :seq 0 :policy :abandon}))
      (p/claim-runnable! st owner 3 0)
      (is (= :committed (:commit-status (finish! st parent owner {}))))
      (let [before (p/load-snapshot st parent)]
        (is (= :committed
               (:commit-status
                 (finish! st child owner
                   {:parent-notification
                    {:workflow-id parent
                     :events [{:event-type :async-completed :seq 0 :last-seq 0 :result :child}]}}))))
        (is (= before (p/load-snapshot st parent)))))

    (testing "terminal status wins over a prior cancellation request"
      (finish! st id owner {})
      (is (= :completed (p/get-workflow-status st id))))))

(defn printer-store-test
  "Event keys and payloads must survive host printer bindings."
  [st]
  (let [id (str "printer-" (random-uuid))
        events [{:event-type :timer-fired :seq 0} {:event-type :timer-fired :seq 1}]
        transition {:workflow-id id :owner-id id :kind :continue :events events}]
    (p/create-workflow! st (creation id id))
    (p/claim-runnable! st id 1 0)
    (binding [*print-length* 1 *print-level* 1]
      (p/commit-transition! st transition))
    (is (= events (vec (rest (p/load-history st id)))))
    (p/commit-transition! st transition)
    (is (= events (vec (rest (p/load-history st id)))))))

(deftest memory-regressions
  (let [st (store/create-store :checked? true)]
    (run-store-tests st)
    (printer-store-test st)))

(deftest result-state-is-validated
  (doseq [[spec-id key status]
          [[::spec/create-result :create-status :created]
           [::spec/commit-result :commit-status :committed]
           [::spec/signal-result :signal-status :accepted]
           [::spec/cancel-result :cancel-status :requested]
           [::spec/wake-result :wake-status :woken]]]
    (is (not (s/valid? spec-id {key status :state :garbage})))
    (is (not (s/valid? spec-id {key status})))
    (is (not (s/valid? spec-id {key status :state nil}))))
  (is (s/valid? ::spec/commit-result {:commit-status :not-running :state nil}))
  (is (s/valid? ::spec/wake-result {:wake-status :terminal-or-not-found :state nil})))

(deftest terminal-history-stays-evicted
  (let [inner (store/create-store)
        st (cache/wrap inner {:max-workflows 2})]
    (doseq [id ["local" "external"]]
      (p/create-workflow! st (creation id "owner")))
    (p/claim-runnable! st "owner" 2 0)
    (finish! st "local" "owner" {})
    (finish! inner "external" "owner" {})
    (doseq [id ["local" "external"]]
      (is (= :completed (:status (p/load-snapshot st id))))
      (is (not (contains? (:entries @(:cache st)) id))))))

(deftest cache-has-an-event-budget
  (let [st (cache/wrap (store/create-store) {:max-workflows 3 :max-events 2})]
    (doseq [id ["a" "b"]] (p/create-workflow! st (creation id "owner")))
    (p/load-snapshot st "a")
    (p/create-workflow! st (creation "c" "owner"))
    (is (= #{"a" "c"} (set (keys (:entries @(:cache st))))))
    (p/claim-runnable! st "owner" 3 0)
    (p/commit-transition! st
      {:workflow-id "a" :owner-id "owner" :kind :continue
       :events [{:event-type :timer-fired :seq 0} {:event-type :timer-fired :seq 1}]})
    (is (= 3 (count (:history (p/load-snapshot st "a")))))
    (is (= #{"c"} (set (keys (:entries @(:cache st))))))))
