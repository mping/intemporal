(ns intemporal.tests.store.jdbc-read-test
  {:integration true}
  (:require
   [clojure.test :refer [deftest is testing]]
   [intemporal.protocol :as p]
   [intemporal.store.jdbc :as jdbc]))

(def ^:private timeout-ms 5000)

(defn- creation [id owner]
  {:workflow-id id :owner-id owner
   :started-event {:event-type :workflow-started :seq -1 :workflow-id id
                   :workflow-fn-name "reads/workflow" :args []}})

(deftest readers-do-not-block-writers
  (with-open [st (jdbc/create-store (jdbc/resolve-jdbc-url))]
    (doseq [read-fn [p/load-workflow-state p/load-snapshot p/load-close-tree]]
      (testing (str read-fn)
        (let [id (str (random-uuid))
              row-read (promise)
              resume (promise)
              query-var (ns-resolve 'intemporal.store.jdbc 'query-one!)
              query @query-var
              pause? (atom true)]
          (p/create-workflow! st (creation id id))
          ;; Pause after reading metadata; a writer must finish before we resume.
          (with-redefs-fn
            {query-var (fn [tx sql]
                         (let [row (query tx sql)]
                           (when (and (= id (:id row)) (compare-and-set! pause? true false))
                             (deliver row-read true)
                             (deref resume (* 3 timeout-ms) nil))
                           row))}
            (fn []
              (let [reader (future (read-fn st id))]
                (try
                  (is (= true (deref row-read timeout-ms :timeout)))
                  (let [writer (future (p/add-signal! st id "go" {:signal-id "s" :payload :go}))]
                    (try
                      (is (= :accepted (:signal-status (deref writer timeout-ms {}))))
                      (finally (deliver resume true)))
                    (is (= :accepted (:signal-status (deref writer timeout-ms {})))))
                  (let [snapshot (deref reader timeout-ms nil)]
                    (is (= 1 (:revision snapshot)))
                    (when (contains? snapshot :signals)
                      (is (empty? (:signals snapshot)) "The read must remain one consistent snapshot")))
                  (finally
                    (deliver resume true)
                    (future-cancel reader)))))))))))

(deftest creation-locks-in-id-order
  (with-open [st (jdbc/create-store (jdbc/resolve-jdbc-url))]
    (let [owner (str (random-uuid))
          parent (str "z-" owner)
          child (str "a-" owner)
          row-var (ns-resolve 'intemporal.store.jdbc 'workflow-row!)
          read-row @row-var
          locks (atom [])]
      (p/create-workflow! st (creation parent owner))
      (with-redefs-fn
        {row-var (fn [& args]
                   (when (= 2 (count args)) (swap! locks conj (second args)))
                   (apply read-row args))}
        #(p/create-workflow! st (assoc (creation child owner)
                                      :parent {:workflow-id parent :seq 0 :policy :terminate})))
      (is (= [child parent] (vec (take 2 @locks)))))))
