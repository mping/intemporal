(ns intemporal.tests.store.fdb-test
  {:integration true}
  (:require
   [clojure.test :refer [deftest is testing]]
   [intemporal.store.fdb :as fdb-store]
   [intemporal.store.checked :as checked]
   [intemporal.protocol :as p]
   [intemporal.tests.store.test-suite :as suite]
   [me.vedang.clj-fdb.FDB :as cfdb]
   [me.vedang.clj-fdb.transaction :as ftr]))

(deftest fdb-store-test
  (testing "FoundationDB Store Implementation"
    (let [db (cfdb/select-api-version 710)
          db (cfdb/open db "docker/fdb.cluster")]

      ;; Run shared suite
      ;; Keep this conformance run isolated.  The FSM store is deliberately
      ;; non-destructive, so reusing one FDB subspace makes each run scan and
      ;; contend with every workflow created by previous test runs.
      (with-open [store (fdb-store/create-store db (str "intemporal-tests-" (random-uuid)))]
        (suite/run-store-tests store)))))

(deftest claims-read-only-scheduled-work
  (let [db (cfdb/open (cfdb/select-api-version 710) "docker/fdb.cluster")
        owner "indexed-claims"
        create (fn [id] {:workflow-id id :owner-id owner
                         :started-event {:event-type :workflow-started :seq -1
                                         :workflow-id id :workflow-fn-name "index/workflow" :args []}})
        read-var (ns-resolve 'intemporal.store.fdb 'fsm-read-workflow)
        read-workflow @read-var
        reads (atom [])]
    (with-open [st (fdb-store/create-store db (str "claim-index-" (random-uuid)))]
      (doseq [id (concat (map #(str "wait-" %) (range 20)) ["due" "future"])]
        (p/create-workflow! st (create id)))
      (doseq [{:keys [workflow-id wake-version]}
              (p/claim-runnable! st owner 22 0)]
        (p/commit-transition! st
          {:workflow-id workflow-id :owner-id owner :kind :park :events []
           :expected-wake-version wake-version
           :next-run-at (case workflow-id "due" 20 "future" 21 nil)}))
      (p/create-workflow! st (create "ready"))
      (with-redefs-fn {read-var (fn [tx root id]
                                (swap! reads conj id)
                                (read-workflow tx root id))}
        #(do
           (is (= #{"due" "ready"}
                              (set (map :workflow-id
                                     (p/claim-runnable! st owner 2 20)))))
           (is (<= (count @reads) 2)
                            "Indefinite and future waits must not be loaded by claims"))))))

(deftest close-tree-uses-sequence-metadata
  (let [db (cfdb/open (cfdb/select-api-version 710) "docker/fdb.cluster")
        history-var (ns-resolve 'intemporal.store.fdb 'fsm-workflow-history)
        history @history-var
        reads (atom 0)]
    (with-open [st (fdb-store/create-store db (str "sequence-index-" (random-uuid)))]
      (p/create-workflow! st
        {:workflow-id "root" :owner-id "owner"
         :started-event {:event-type :workflow-started :seq -1 :workflow-id "root"
                         :workflow-fn-name "index/workflow" :args []}})
      (p/claim-runnable! st "owner" 1 0)
      (doseq [events [[{:event-type :timer-fired :seq 20}]
                      [{:event-type :timer-fired :seq 2} {:event-type :timer-fired :seq 20}]]]
        (p/commit-transition! st
          {:workflow-id "root" :owner-id "owner" :kind :continue :events events}))
      (with-redefs-fn {history-var (fn [& args]
                                    (swap! reads inc)
                                    (apply history args))}
        #(is (= 21 (:next-terminal-seq (p/load-close-tree st "root")))))
      (is (zero? @reads) "Closing a tree must not reload its event histories")
      ;; Simulate a pre-metadata workflow and verify lazy compatibility.
      (let [root-fn @(ns-resolve 'intemporal.store.fdb 'fsm-root)
            read-fn @(ns-resolve 'intemporal.store.fdb 'fsm-read-workflow)
            write-fn @(ns-resolve 'intemporal.store.fdb 'fsm-write-workflow!)
            root (root-fn (:root-subspace (checked/unwrap st)))]
        (ftr/run db
          (fn [tx]
            (let [wf (read-fn tx root "root")]
              (write-fn tx root "root" wf (dissoc wf :max-seq)))))
        (is (= 21 (:next-terminal-seq (p/load-close-tree st "root"))))
        (p/commit-transition! st
          {:workflow-id "root" :owner-id "owner" :kind :continue
           :events [{:event-type :timer-fired :seq 3}]})
        (with-redefs-fn {history-var (fn [& args]
                                      (swap! reads inc)
                                      (apply history args))}
          #(is (= 21 (:next-terminal-seq (p/load-close-tree st "root")))))
        (is (zero? @reads) "The next append backfills the sequence metadata")))))

(deftest signal-head-read-is-bounded
  (let [db (cfdb/open (cfdb/select-api-version 710) "docker/fdb.cluster")
        root-fn @(ns-resolve 'intemporal.store.fdb 'fsm-root)
        status-fn @(ns-resolve 'intemporal.store.fdb 'fsm-transition-status)
        range-var (ns-resolve 'intemporal.store.fdb 'ordered-range)
        read-range @range-var
        limits (atom [])]
    (with-open [st (fdb-store/create-store db (str "signal-index-" (random-uuid)) :checked? false)]
      (p/create-workflow! st
        {:workflow-id "root" :owner-id "owner"
         :started-event {:event-type :workflow-started :seq -1 :workflow-id "root"
                         :workflow-fn-name "index/workflow" :args []}})
      (p/claim-runnable! st "owner" 1 0)
      (doseq [name ["a" "z" "z"]]
        (p/add-signal! st "root" name {:signal-id (str (random-uuid)) :payload name}))
      (let [workflow (p/load-workflow-state st "root")
            first-signal (first (get-in workflow [:signals "z"]))
            transition {:workflow-id "root" :owner-id "owner" :kind :continue :events []
                        :consume-signals [(assoc first-signal :signal-name "z")]}
            root (root-fn (:root-subspace st))]
        (with-redefs-fn {range-var (fn [& args]
                                    (swap! limits conj (nth args 3 nil))
                                    (apply read-range args))}
          #(is (= :committed
                  (ftr/run db
                    (fn [tx] (status-fn tx root transition {"root" workflow}))))))
        (is (= [1] @limits) "FIFO validation needs only the requested signal's first entry")))))
