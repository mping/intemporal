(ns intemporal.debug.source
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

(defmacro scenario-sources
  "Embed the actual source so displayed examples cannot drift from the workflows."
  []
  (let [source (slurp (io/resource "intemporal/debug/scenarios.cljs"))
        lines (vec (str/split-lines source))
        forms (with-open [reader (LineNumberingPushbackReader. (StringReader. source))]
                (binding [*read-eval* false]
                  (loop [result {}]
                    (if-let [form (read {:eof nil} reader)]
                      (let [start (dec (:line (meta form)))
                            end (.getLineNumber reader)]
                        (recur (assoc result (second form)
                                      (str/join "\n" (subvec lines start end)))))
                      result))))
        workflows {:showcase '[child showcase]
                   :timeout '[signal-timeout]
                   :failure '[failure]
                   :cancellation '[waiting-child cancellation]
                   :recovery '[recovery]}]
    (into {:all source}
          (map (fn [[id names]]
                 [id (str/join "\n\n" (map #(or (get forms %)
                                                (throw (ex-info "Scenario source missing" {:name %})))
                                            names))]))
          workflows)))
