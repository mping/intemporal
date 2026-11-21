(ns intemporal.tests.store.key-test
  (:require
   [clojure.test :refer [deftest is]]
   [intemporal.internal.domain :as domain]
   [intemporal.store.fdb]
   [intemporal.store.jdbc]))

(deftest keys-ignore-printer-limits
  (let [jdbc-key @(ns-resolve 'intemporal.store.jdbc 'durable-key)
        fdb-key @(ns-resolve 'intemporal.store.fdb 'fsm-history-identity-key)
        events [{:event-type :activity-completed :seq 1}
                {:event-type :activity-completed :seq 2}]]
    (doseq [key-fn [#(jdbc-key (domain/event-identity %)) #(fdb-key "wf" %)]]
      (let [expected (mapv key-fn events)]
        (doseq [[length level] [[1 nil] [nil 0] [1 1]]]
          (let [actual (binding [*print-length* length *print-level* level]
                         (mapv key-fn events))]
            (is (= expected actual))
            (is (apply not= actual))))))))
