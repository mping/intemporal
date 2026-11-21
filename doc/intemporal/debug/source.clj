(ns intemporal.debug.source
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

(def ^:private workflow-calls
  '#{lookup book undo check wf/async wf/join wf/join-all wf/join-any
     wf/sleep wf/wait-for-signal wf/wait-for-signal-with-timeout
     wf/run-child-workflow wf/run-child-workflow-async wf/run-child-workflow-detached
     wf/compensate})

(defn- instrument [form]
  ;; Preserve forms and metadata; markers neither allocate sequences nor persist events.
  (cond
    (and (seq? form) (#{'quote 'var} (first form))) form
    (seq? form)
    (let [call (first form)
          traced (with-meta (apply list (map instrument form)) (meta form))
          line (:line (meta form))]
      (if (and line (or (workflow-calls call)
                        (and (seq? call) (= 'wf/stub (first call)))))
        `(do (intemporal.debug.location/mark! ~line) ~traced)
        traced))
    (vector? form) (with-meta (mapv instrument form) (meta form))
    (map? form) (with-meta (into (empty form) (map (fn [[k v]] [k (instrument v)])) form) (meta form))
    :else form))

(defmacro defn-workflow
  "Add source markers to demo workflows without changing the library macro."
  [name args & body]
  `(intemporal.core/defn-workflow ~name ~args ~@(map instrument body)))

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
                                      {:text (str/join "\n" (subvec lines start end))
                                       :lines (vec (range (inc start) (inc end)))})))
                      result))))
        workflows {:showcase '[child showcase]
                   :timeout '[signal-timeout]
                   :failure '[failure]
                   :cancellation '[waiting-child cancellation]
                   :recovery '[recovery]}]
    (into {:all {:text source :lines (vec (range 1 (inc (count lines))))}}
          (map (fn [[id names]]
                 (let [parts (map #(or (get forms %)
                                      (throw (ex-info "Scenario source missing" {:name %}))) names)]
                   [id {:text (str/join "\n\n" (map :text parts))
                        :lines (vec (mapcat identity (interpose [nil] (map :lines parts))))}])))
          workflows)))
