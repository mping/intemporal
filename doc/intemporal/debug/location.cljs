(ns intemporal.debug.location)

(def ^:dynamic *record!* nil)

(defn mark!
  "Record a demo call site only while the debug interpreter is replaying."
  [line]
  (when *record!* (*record!* line)))
