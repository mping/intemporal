(ns intemporal.debug
  (:require [clojure.string :as str]
            [hiccups.runtime]
            [intemporal.debug.runtime :as runtime]
            [intemporal.debug.scenarios :as scenarios])
  (:require-macros [hiccups.core :refer [html]]
                   [intemporal.debug.source :refer [scenario-sources]]))

(defonce ^:private app (atom nil))
(def ^:private refresh-ms 100)
(def ^:private source-code (scenario-sources))

(defn- element [id] (.getElementById js/document id))
(defn- set-html! [id markup] (set! (.-innerHTML (element id)) markup))
(defn- set-text! [id value] (set! (.-textContent (element id)) value))
(defn- short-name [s] (last (str/split (str s) #"/")))

(defn- render-code! [id source]
  (set-html! id
    (html (map (fn [line text]
                 [:span {:class "source-line" :data-line line}
                  [:span {:class "line-number" :aria-hidden "true"} (or line "")]
                  text])
               (:lines source) (str/split-lines (:text source))))))

(defn- highlight-code! [{:keys [workflow-id lines]}]
  (let [selected (set lines)]
    (doseq [node (array-seq (.querySelectorAll js/document ".source-line"))]
      (let [current? (boolean (selected (js/Number (.getAttribute node "data-line"))))]
        (.toggle (.-classList node) "current" current?)
        (if current?
          (.setAttribute node "aria-current" "step")
          (.removeAttribute node "aria-current"))))
    (set-text! "code-location"
               (if (seq lines)
                 (str workflow-id " · " (if (= 1 (count lines)) "line " "lines ") (str/join ", " lines))
                 "Step to replay a workflow call."))))

(def ^:private nodes
  [[:load-snapshot 130 80] [:replay 430 80] [:load-close-tree 780 80]
   [:effect 130 290] [:commit 430 290] [:done 780 290]])

;; Route the reducer's edges explicitly so the layout stays stable on each step.
(def ^:private edges
  [[:load-snapshot :load-snapshot "M90,58 C25,0 230,0 170,58" 130 24 "begin / load"]
   [:load-snapshot :replay "M210,80 L350,80" 280 69 "snapshot loaded"]
   [:load-snapshot :done "M130,102 L130,170 L780,170 L780,268" 650 160 "missing / terminal"]
   [:replay :commit "M405,102 L405,268" 355 210 "replay plan"]
   [:replay :load-close-tree "M510,80 L690,80" 600 69 "terminal outcome"]
   [:replay :done "M465,102 L690,268" 620 225 "interrupted"]
   [:commit :load-snapshot "M390,268 L170,102" 235 205 "reload / conflict"]
   [:commit :effect "M350,280 L210,280" 280 268 "pre-effect committed"]
   [:effect :commit "M210,305 L350,305" 280 326 "effect result"]
   [:commit :load-close-tree "M470,268 L740,102" 635 125 "child ID conflict"]
   [:load-close-tree :commit "M765,102 L495,268" 650 248 "close tree loaded"]
   [:commit :done "M510,290 L700,290" 605 279 "return / ownership lost"]
   [:effect :done "M130,312 L130,365 L780,365 L780,312" 470 356 "interrupted"]
   [:done :done "M860,280 C945,205 945,365 860,300" 912 240 "any input"]])

(defn- diagram [phase transition]
  (html
    [:svg {:viewBox "0 0 970 390" :role "img" :aria-label "Six-phase internal workflow FSM"}
     [:defs
      [:marker {:id "arrow" :viewBox "0 0 10 10" :refX 9 :refY 5
                :markerWidth 7 :markerHeight 7 :orient "auto-start-reverse"}
       [:path {:d "M0,0 L10,5 L0,10 z" :fill "#728298"}]]]
     (for [[from to path x y label] edges]
       [:g {:class (str "edge" (when (= [from to] [(:from transition) (:to transition)]) " current"))}
        [:path {:d path :marker-end "url(#arrow)"}]
        [:text {:x x :y y :text-anchor "middle"} label]])
     (for [[id x y] nodes]
       [:g {:class (str "node" (when (= phase id) " current")) :data-phase (name id)}
        [:rect {:x (- x (if (= id :load-close-tree) 90 80)) :y (- y 22)
                :width (if (= id :load-close-tree) 180 160) :height 44 :rx 8}]
        [:text {:x x :y (+ y 5) :text-anchor "middle"} (name id)]])]))

(defn- history-table [workflows]
  (html
    [:table
     [:thead [:tr (for [label ["Workflow" "Event" "Seq" "Time" "Activity / signal" "Attempts" "Result / error"]]
                    [:th {:scope "col"} label])]]
     [:tbody
      (for [{:keys [workflow-id history]} workflows event history]
        [:tr
         [:td workflow-id] [:td {:class "event"} (name (:event-type event))]
         [:td (:seq event)]
         [:td (when-let [t (:timestamp event)] (.toLocaleTimeString (js/Date. t)))]
         [:td (or (some-> (:activity-name event) short-name) (:signal-name event) (:child-workflow-id event) "—")]
         [:td (or (:attempts event) "—")]
         [:td [:details [:summary (let [s (pr-str (or (:result event) (:error event) (:payload event) (:args event) "details"))]
                                   (if (> (count s) 80) (str (subs s 0 80) "…") s))]
               [:pre (pr-str event)]]]])]]))

(defn- observed [model]
  (let [events (mapcat :history (:workflows model))
        types (set (map :event-type events))
        activities (set (keep #(some-> (:activity-name %) short-name) events))]
    {:protocol (contains? activities "lookup")
     :activity (types :activity-completed) :retry (types :activity-attempt-failed)
     :async (types :async-completed) :join-any (types :join-any-completed)
     :child (types :child-workflow-scheduled) :timer (types :timer-fired)
     :signal (types :signal-received) :signal-timeout (types :signal-wait-completed)
     :compensation (contains? activities "release") :failed (types :workflow-failed)
     :cancelled (types :workflow-cancelled) :terminated (types :workflow-terminated)
     :abandon (some #(and (= :abandon (get-in % [:parent :policy])) (= :completed (:status %))) (:workflows model))
     :restart (pos? (:restarts model))}))

(defn- render-state! [model]
  (set-html! "state"
    (html [:div
           (for [{:keys [workflow-id status run-state cancel-requested?]} (:workflows model)]
             [:div {:style "margin-bottom:14px"}
              [:strong workflow-id]
              [:dl [:dt "Status"] [:dd (name status)]
               [:dt "Scheduling"] [:dd (name run-state)]
               (when cancel-requested? (list [:dt "Cancellation"] [:dd "requested"]))]])
           [:p {:class "muted"} (str (count (:trace model)) " commands · " (:restarts model) " restarts")]]))
  (set-html! "counts"
    (html [:dl
           (for [[activity count] (sort-by key (frequencies (map :activity (:calls model))))]
             (list [:dt (short-name activity)] [:dd count]))]))
  (let [seen (observed model)]
    (set-html! "features"
      (html (for [feature (get-in model [:scenario :features])]
              [:span {:class (str "chip" (when (seen feature) " seen"))}
               (str (if (seen feature) "✓ " "○ ") (name feature))])))))

(defn- render-trace! [trace]
  (set-html! "trace"
    (html [:table
           [:thead [:tr (for [label ["#" "Workflow" "Command" "Transition" "Commit result"]] [:th label])]]
           [:tbody (for [[i {:keys [workflow-id op from to commit-status]}] (reverse (map-indexed vector trace))]
                     [:tr [:td (inc i)] [:td workflow-id] [:td (name op)]
                      [:td (str (some-> from name) " → " (some-> to name))]
                      [:td (some-> commit-status name)]])]])))

(defn- refresh! []
  (when-let [{:keys [session rendered target-ids]} @app]
    (let [model (runtime/snapshot session)
          workflows (:workflows model)
          ids (mapv :workflow-id workflows)
          stable (dissoc model :wait-ms)]
      (when (not= ids target-ids)
        (let [selected (.-value (element "target"))]
          (set-html! "target" (html (for [id ids] [:option {:value id} id])))
          (when (some #{selected} ids) (set! (.-value (element "target")) selected)))
        (swap! app assoc :target-ids ids))
      (let [selected (some #(when (= (:workflow-id %) (.-value (element "target"))) %) workflows)
            inactive? (or (:busy? model) (= :terminal (:run-state selected)))]
        (set! (.-disabled (element "step")) (not (:can-step? model)))
        (set! (.-disabled (element "signal")) (or inactive? (:cancel-requested? selected)))
        (set! (.-disabled (element "cancel")) (or inactive? (:cancel-requested? selected)))
        (set! (.-disabled (element "restart")) (:busy? model)))
      (set-text! "deadline" (if-let [ms (:wait-ms model)] (str "Next deadline in " ms " ms") ""))
      (when (not= stable rendered)
        (swap! app assoc :rendered stable)
        (set-text! "message" (:message model))
        (set-text! "hint" (get-in model [:scenario :hint]))
        (highlight-code! (:location model))
        (let [response (or (:active model) (:last model))]
          (set-text! "active-id" (get-in response [:machine :workflow-id] "— unclaimed"))
          (set-html! "diagram" (diagram (get-in response [:machine :phase]) (last (:trace model)))))
        (set-html! "history" (history-table workflows))
        (set-text! "event-count" (str "· " (reduce + (map #(count (:history %)) workflows)) " events"))
        (render-state! model)
        (render-trace! (:trace model))))))

(defn- reset-run! []
  (when-let [session (:session @app)] (runtime/dispose! session))
  (let [id (keyword (.-value (element "scenario")))
        scenario (scenarios/create id)]
    (swap! app assoc :session (runtime/create scenario) :rendered nil :target-ids nil)
    (set-text! "code-label" (str "· " (:label scenario)))
    (render-code! "scenario-code" (get source-code id)))
  (refresh!))

(defn- action! [f]
  (try
    (f (:session @app))
    (refresh!)
    (catch :default e (set-text! "message" (str "Error: " (ex-message e))))))

(defn init []
  (when-let [timer (:timer @app)] (js/clearInterval timer))
  (when-let [session (:session @app)] (runtime/dispose! session))
  (reset! app {})
  (set-html! "scenario" (html (for [{:keys [id label]} scenarios/catalog]
                                [:option {:value (name id)} label])))
  (set! (.-onclick (element "step")) #(action! runtime/step!))
  (set! (.-onclick (element "reset")) reset-run!)
  (set! (.-onchange (element "scenario")) reset-run!)
  (set! (.-onchange (element "target")) refresh!)
  (set! (.-onclick (element "signal")) #(action! (fn [s] (runtime/signal! s (.-value (element "target"))))))
  (set! (.-onclick (element "cancel")) #(action! (fn [s] (runtime/cancel! s (.-value (element "target"))))))
  (set! (.-onclick (element "restart")) #(action! runtime/restart!))
  (set! (.-onpagehide js/window)
        (fn [_]
          (js/clearInterval (:timer @app))
          (runtime/dispose! (:session @app))))
  (render-code! "scenario-source" (:all source-code))
  (reset-run!)
  (swap! app assoc :timer (js/setInterval refresh! refresh-ms)))
