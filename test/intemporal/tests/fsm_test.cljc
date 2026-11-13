(ns intemporal.tests.fsm-test
  (:require
   [intemporal.internal.fsm :as fsm]
   #?(:clj [clojure.test :refer [deftest is testing]]
      :cljs [cljs.test :refer-macros [deftest is testing]])))

(def claim {:workflow-id "workflow" :owner-id "engine-a" :wake-version 4})

(def snapshot {:workflow-id "workflow"
               :owner-id "engine-a"
               :status :running
               :run-state :running
               :wake-version 4
               :revision 3
               :history-revision 2
               :cancel-requested? false
               :signals {}
               :history []})

(def ^:private close-tree
  {:workflow-id "workflow" :revision 3 :status :running
   :next-terminal-seq 9
   :children [{:workflow-id "child" :revision 2 :status :running
               :next-terminal-seq 1 :policy :terminate :children []}]})

(defn- advance
  [response input]
  (fsm/step (:machine response) input))

(defn- begin-replay
  []
  (-> (fsm/step (fsm/start claim) {:type :begin})
      (advance {:type :snapshot-loaded :snapshot snapshot})))

(defn- replay
  [result]
  (advance (begin-replay)
           {:type :replay-returned :replay result :now-ms 10}))

(defn- committed
  [response]
  (advance response {:type :commit-result :result {:commit-status :committed}}))

(defn- timer-replay
  [fire-at]
  {:status :suspended :suspension-type :timer
   :suspension-data {:seq 0 :fire-at fire-at}})

(defn- activity-replay
  []
  {:status :suspended :suspension-type :activity
   :suspension-data {:seq 0 :activity-name "example/activity" :args [1]}
   :pending-events [{:event-type :activity-scheduled :seq 0}]})

(defn- terminal-commit
  [result]
  (advance (replay result) {:type :close-tree-loaded :tree close-tree}))

(defn- outcome-commit
  []
  (-> (replay (activity-replay))
      committed
      (advance {:type :effect-result
                :result {:outcome {:status :success :result :ok :attempts 1 :duration 2}
                         :now-ms 12}})))

;; Exercise interpreter inputs so traces cover planning as well as dispatch.
(deftest snapshot-to-park-trace
  (let [r0 (fsm/step (fsm/start claim) {:type :begin})
        r1 (advance r0 {:type :snapshot-loaded :snapshot snapshot})
        r2 (advance r1 {:type :replay-returned :now-ms 10 :replay (timer-replay 100)})
        r3 (committed r2)]
    (is (= {:op :load-snapshot :workflow-id "workflow"} (:command r0)))
    (is (= :invoke-replay (get-in r1 [:command :op])))
    (is (= {:op :commit-transition
            :transition {:workflow-id "workflow" :owner-id "engine-a"
                         :kind :park :expected-wake-version 4
                         :events [] :next-run-at 100}}
           (:command r2)))
    (is (= {:op :return :value {:status :parked :workflow-id "workflow"}}
           (:command r3)))
    (is (fsm/done? (:machine r3)))))

(deftest effect-commit-order
  (let [pre (replay (activity-replay))
        effect (committed pre)
        outcome (outcome-commit)]
    (is (= :commit-transition (get-in pre [:command :op])))
    (is (= [{:event-type :activity-scheduled :seq 0}]
           (get-in pre [:command :transition :events])))
    (is (= :execute-activity (get-in effect [:command :op])))
    (is (= {:kind :activity :suspension (:suspension-data (activity-replay))}
           (get-in effect [:command :effect])))
    (is (= :commit-transition (get-in outcome [:command :op])))
    (is (= [{:event-type :activity-completed :seq 0 :activity-name "example/activity"
             :result :ok :attempts 1 :duration-ms 2 :timestamp 12}]
           (get-in outcome [:command :transition :events])))
    (is (= :load-snapshot (get-in (committed outcome) [:command :op])))))

(deftest terminal-close-trace
  (doseq [status [:completed :failed :cancelled]]
    (let [r0 (replay {:status status :result :done :error {:message "failed"}})
          r1 (advance r0 {:type :close-tree-loaded :tree close-tree})
          r2 (committed r1)]
      (is (= {:op :load-close-tree :workflow-id "workflow"} (:command r0)))
      (is (= :commit-transition (get-in r1 [:command :op])))
      (is (= [{:op :terminate :workflow-id "child" :terminal-status :terminated
               :events [{:event-type :workflow-terminated :seq 1
                         :workflow-id "child" :timestamp 10}]}]
             (get-in r1 [:command :transition :close-actions])))
      (is (= {"workflow" 3 "child" 2}
             (get-in r1 [:command :transition :expected-related-revisions])))
      (is (= status (get-in r1 [:command :transition :terminal-status])))
      (is (= status (get-in r2 [:command :value :status])))
      (is (= :return (get-in r2 [:command :op])))
      (is (= :workflow-terminal (get-in r1 [:emissions 0 :event]))))))

(defn- commit-cases
  []
  {:continue (replay (timer-replay 5))
   :creation (replay {:status :completed :pending-creations [{:workflow-id "child"}]})
   :park (replay (timer-replay 100))
   :pre-effect (replay (activity-replay))
   :effect (outcome-commit)
   :terminal (terminal-commit {:status :completed :result :done})})

(deftest commit-result-matrix
  (doseq [[kind response] (commit-cases)]
    (testing (name kind)
      (doseq [status [:conflict :wake-raced]]
        (let [result (advance response {:type :commit-result :result {:commit-status status}})]
          (is (= {:op :load-snapshot :workflow-id "workflow"} (:command result)))
          (is (empty? (:emissions result)))))
      (doseq [status [:not-owner :not-running :terminal]]
        (is (= {:op :return :value {:status :interrupted :workflow-id "workflow"}}
               (:command (advance response {:type :commit-result
                                            :result {:commit-status status}})))))
      (is (= (case kind
               (:continue :creation :effect) :load-snapshot
               :pre-effect :execute-activity
               (:park :terminal) :return)
             (get-in (committed response) [:command :op])))
      (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
                   (advance response {:type :commit-result
                                      :result {:commit-status :unknown}}))))))

(deftest creation-conflict-trace
  (let [r0 (:creation (commit-cases))
        r1 (advance r0 {:type :commit-result :result {:commit-status :creation-conflict}})
        r2 (advance r1 {:type :close-tree-loaded :tree close-tree})
        r3 (committed r2)]
    (is (= :load-close-tree (get-in r1 [:command :op])))
    (is (= :failed (get-in r2 [:command :transition :terminal-status])))
    (is (nil? (get-in r2 [:command :transition :create-workflows])))
    (is (= :intemporal/child-id-conflict
           (get-in r3 [:command :value :error :data :error/type])))))

(deftest async-commit-trace
  (let [runnable {:activity-name "example/activity" :activity-seq 0 :handle-seq 1}
        pre (replay {:status :suspended :pending-asyncs [runnable]})
        effect (committed pre)
        transition {:workflow-id "workflow" :owner-id "engine-a" :kind :continue
                    :events [{:event-type :async-completed :seq 1 :result :ok}]}
        outcome (advance effect {:type :effect-result :result {:transition transition}})]
    (is (= :commit-transition (get-in pre [:command :op])))
    (is (= :execute-async (get-in effect [:command :op])))
    (is (= [runnable] (get-in effect [:command :effect :runnable])))
    (is (= transition (get-in outcome [:command :transition])))
    (is (= :load-snapshot (get-in (committed outcome) [:command :op])))))

(deftest retry-outcome-before-park
  (let [attempt {:event-type :activity-attempt-failed :seq 0 :attempts 1
                 :will-retry true :retry-at 30}
        effect (committed (replay (activity-replay)))
        outcome (advance effect {:type :effect-result
                                 :result {:now-ms 12
                                          :outcome {:status :retry-scheduled :retry-at 30
                                                    :attempt-event attempt}}})
        reloaded (committed outcome)
        retry (-> reloaded
                  (advance {:type :snapshot-loaded :snapshot (assoc snapshot :history [attempt])})
                  (advance {:type :replay-returned :now-ms 12
                            :replay (assoc-in (activity-replay)
                                              [:suspension-data :attempt-state] attempt)}))]
    (is (= :continue (get-in outcome [:command :transition :kind])))
    (is (= [attempt] (get-in outcome [:command :transition :events])))
    (is (= :park (get-in retry [:command :transition :kind])))
    (is (= 30 (get-in retry [:command :transition :next-run-at])))))

(deftest shutdown-and-done
  (let [active (concat [(fsm/step (fsm/start claim) {:type :begin})
                       (begin-replay)
                       (committed (replay (activity-replay)))
                       (replay {:status :completed :result :done})]
                      (vals (commit-cases)))]
    (doseq [response active]
      (is (= {:op :return :value {:status :interrupted :workflow-id "workflow"}}
             (:command (advance response {:type :shutdown}))))))
  (let [done (committed (terminal-commit {:status :completed :result :done}))]
    (doseq [input [{:type :shutdown} {:type :begin} {:type :unknown}]]
      (is (= (:command done) (:command (advance done input)))))))

(deftest unified-commit-and-reload
  (doseq [[kind response] (commit-cases)]
    (testing (name kind)
      (is (= :commit (get-in response [:machine :phase])))
      (let [reloaded (advance response {:type :commit-result
                                       :result {:commit-status :conflict}})]
        (is (= {:phase :load-snapshot :workflow-id "workflow"
                :owner-id "engine-a" :iterations 1}
               (:machine reloaded)))))))

(deftest reject-unused-input-paths
  (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
               (replay {:plan {:kind :return :result :bypass}})))
  (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
               (advance (committed (replay (activity-replay)))
                        {:type :effect-result
                         :result {:retry-plan {:kind :return :result :bypass}}})))
  (doseq [[kind response] (dissoc (commit-cases) :creation)]
    (testing (name kind)
      (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
                   (advance response {:type :commit-result
                                      :result {:commit-status :creation-conflict}})))))
  (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
               (fsm/step {:phase :unknown} {:type :shutdown}))))

(deftest terminal-conflict-replans
  (let [old (terminal-commit {:status :completed :result :old})
        reloaded (advance old {:type :commit-result :result {:commit-status :conflict}})
        snapshot (assoc snapshot :revision 8 :parent {:workflow-id "parent" :seq 4})
        replayed (-> reloaded
                     (advance {:type :snapshot-loaded :snapshot snapshot})
                     (advance {:type :replay-returned :now-ms 20
                               :replay {:status :failed :error {:message "new"}}}))
        terminal (advance replayed {:type :close-tree-loaded
                                    :tree (assoc close-tree :revision 8 :next-terminal-seq 12)})
        transition (get-in terminal [:command :transition])]
    (is (= 2 (get-in terminal [:machine :iterations])))
    (is (= {:event-type :workflow-failed :seq 12 :timestamp 20 :error {:message "new"}}
           (last (:events transition))))
    (is (= 8 (get-in transition [:expected-related-revisions "workflow"])))
    (is (= "parent" (get-in transition [:parent-notification :workflow-id])))
    (is (= {:status :failed :workflow-id "workflow" :error {:message "new"}}
           (get-in (committed terminal) [:command :value])))))

(deftest input-boundaries
  (doseq [status [nil :completed :failed :cancelled :terminated]]
    (let [response (fsm/step (fsm/start claim)
                             {:type :snapshot-loaded
                              :snapshot (when status (assoc snapshot :status status))})]
      (is (= :return (get-in response [:command :op])))
      (is (= (or status :not-found) (get-in response [:command :value :status])))))
  (is (= :interrupted (get-in (replay {:status :interrupted}) [:command :value :status])))
  (is (= :interrupted
         (get-in (advance (committed (replay (activity-replay))) {:type :interrupted})
                 [:command :value :status])))
  (doseq [response [(fsm/step (fsm/start claim) {:type :begin})
                    (begin-replay)
                    (replay (timer-replay 100))
                    (committed (replay (activity-replay)))
                    (replay {:status :completed :result :done})]]
    (is (thrown? #?(:clj clojure.lang.ExceptionInfo :cljs cljs.core/ExceptionInfo)
                 (advance response {:type :unknown})))))

(deftest signal-plan-selects-and-consumes-the-exact-snapshot-envelope
  (let [snapshot (assoc snapshot :signals {"approve"
                                           [{:queue-id 7 :signal-id "first" :payload :yes}
                                            {:queue-id 8 :signal-id "second" :payload :no}]})
        plan (fsm/suspension-plan
               (select-keys claim [:workflow-id :owner-id])
               snapshot 42 :wait-signal
               {:seq 3 :signal-name "approve"}
               [{:event-type :signal-wait-scheduled :seq 3 :deadline 100}])]
    (is (= :continue (:kind plan)))
    (is (= [{:signal-name "approve" :queue-id 7 :signal-id "first"}]
           (get-in plan [:transition :consume-signals])))
    (is (= {:event-type :signal-received :seq 3 :signal-name "approve"
            :signal-id "first" :payload :yes :timestamp 42}
           (last (get-in plan [:transition :events]))))
    (is (= [{:event :signal-received :signal-name "approve" :payload :yes}
            {:event :workflow-suspended :suspension-type :wait-signal}
            {:event :workflow-resumed}]
           (:emissions plan)))))

(deftest timer-plan-is-wake-guarded-when-it-parks
  (let [plan (fsm/suspension-plan
               (select-keys claim [:workflow-id :owner-id]) snapshot 10 :timer
               {:seq 5 :fire-at 50}
               [{:event-type :timer-scheduled :seq 5 :fire-at 50}])]
    (is (= :park (:kind plan)))
    (is (= :timer (:reason plan)))
    (is (= 4 (get-in plan [:transition :expected-wake-version])))
    (is (= 50 (get-in plan [:transition :next-run-at])))))

(deftest terminal-plan-closes-non-abandoned-descendants-with-one-revision-set
  (let [tree {:workflow-id "workflow" :revision 3 :status :running
              :next-terminal-seq 9
              :children [{:workflow-id "terminate" :revision 4 :status :running
                          :next-terminal-seq 2 :policy :terminate :children []}
                         {:workflow-id "cancel" :revision 5 :status :running
                          :next-terminal-seq 3 :policy :cascade-cancel
                          :children [{:workflow-id "nested" :revision 6 :status :running
                                      :next-terminal-seq 1 :policy :terminate :children []}]}
                         {:workflow-id "abandoned" :revision 7 :status :running
                          :next-terminal-seq 0 :policy :abandon :children []}]}
        plan (fsm/terminal-plan (select-keys claim [:workflow-id :owner-id])
                                snapshot tree 100 :completed [] :done)]
    (is (= {:status :completed :workflow-id "workflow" :result :done}
           (:result plan)))
    (is (= #{"terminate" "cancel" "nested"}
           (set (map :workflow-id (:close-actions plan)))))
    (is (= #{"workflow" "terminate" "cancel" "nested"}
           (set (keys (get-in plan [:transition :expected-related-revisions])))))
    (is (= {:event-type :workflow-completed :seq 9 :timestamp 100 :result :done}
           (last (get-in plan [:transition :events]))))))

(deftest activity-plan-commits-scheduling-before-execution-or-parks-a-retry
  (let [effect-plan (fsm/suspension-plan
                      (select-keys claim [:workflow-id :owner-id]) snapshot 10 :activity
                      {:seq 2 :activity-name "example/activity" :args [1]
                       :attempt-state nil}
                      [{:event-type :activity-scheduled :seq 2
                        :activity-name "example/activity"}])
        retry-plan (fsm/suspension-plan
                     (select-keys claim [:workflow-id :owner-id]) snapshot 10 :activity
                     {:seq 2 :activity-name "example/activity"
                      :attempt-state {:will-retry true :retry-at 30}}
                     [])]
    (is (= :effect (:kind effect-plan)))
    (is (= :continue (get-in effect-plan [:pre-transition :kind])))
    (is (= [{:event-type :activity-scheduled :seq 2
             :activity-name "example/activity"}]
           (get-in effect-plan [:pre-transition :events])))
    (is (= :park (:kind retry-plan)))
    (is (= :retry (:reason retry-plan)))
    (is (= 30 (get-in retry-plan [:transition :next-run-at])))))
