(ns citena.ui.app
  "Root ClojureScript UIx interactive viewer application for Citena
  `view-model.json`.

  HTML contract:
  - Mounts onto `#citena-viewer-root` (falling back to `#citena-root`, `#app`,
    `#root`, or a created container in `document.body`).
  - Hydrates from an inline `<script id=\"citena-view-model\" type=\"application/json\">`
    element when present (`--single-file` mode), or fetches `./view-model.json`
    over same-origin HTTP (`citena serve` and static directory mode).
  - Synchronizes active filter/disclosure state with the URL hash query string
    so deep links work identically over `http://` and `file://`."
  (:require
   [citena.ui.derivation :as derivation]
   [citena.ui.filters :as filters]
   [citena.ui.model :as model]
   [citena.ui.pincite :as pincite]
   [clojure.string :as str]
   [uix.core :as uix :refer [defui $]]
   [uix.dom]))

(def ^:private origin-card-border-classes
  {"cited" "border-l-blue-600 dark:border-l-blue-400"
   "original" "border-l-violet-600 dark:border-l-violet-400"
   "uncited" "border-l-orange-600 dark:border-l-orange-400"})

(def ^:private origin-badge-classes
  {"cited" "bg-blue-100 text-blue-800 dark:bg-blue-950/70 dark:text-blue-200"
   "original" "bg-violet-100 text-violet-800 dark:bg-violet-950/70 dark:text-violet-200"
   "uncited" "bg-orange-100 text-orange-800 dark:bg-orange-950/70 dark:text-orange-200"})

(def ^:private enforcement-badge-classes
  {"blocking" "bg-emerald-100 text-emerald-800 dark:bg-emerald-950/70 dark:text-emerald-200"
   "advisory" "bg-amber-100 text-amber-800 dark:bg-amber-950/70 dark:text-amber-200"
   "prompt_only" "bg-slate-200 text-slate-700 dark:bg-slate-800 dark:text-slate-300"})

(def ^:private drift-badge-classes
  {"fresh" "bg-green-100 text-green-800 dark:bg-green-950/70 dark:text-green-200"
   "ambient_update" "bg-sky-100 text-sky-800 dark:bg-sky-950/70 dark:text-sky-200"
   "context_drift" "bg-amber-100 text-amber-800 dark:bg-amber-950/70 dark:text-amber-200"
   "quote_drift" "bg-rose-100 text-rose-800 dark:bg-rose-950/70 dark:text-rose-200"
   "unanchored" "bg-slate-200 text-slate-700 dark:bg-slate-800 dark:text-slate-300"})

(def ^:private badge-base-class
  "inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-xs font-semibold")

(def ^:private chip-base-class
  "inline-flex items-center rounded border border-slate-200 bg-slate-100 px-1.5 py-0.5 text-[11px] text-slate-700 dark:border-slate-700 dark:bg-slate-800 dark:text-slate-200")

(defui enforcement-chip-row
  [{:keys [badge]}]
  (let [mode (or (:mode badge) "prompt_only")
        label (get model/enforcement-label-by-id mode mode)
        stages (:stages badge)
        tools (:tools badge)
        rule-ids (:rule_ids badge)]
    ($ :div {:class "flex flex-wrap items-center gap-1.5"
             :aria-label "Enforcement coverage"}
       ($ :span {:class (str badge-base-class " "
                             (get enforcement-badge-classes mode (get enforcement-badge-classes "prompt_only")))}
          label)
       (for [stage stages]
         ($ :span {:key (str "stage-" stage)
                   :class chip-base-class
                   :title "Norma enforcement stage"}
            stage))
       (for [tool tools]
         ($ :span {:key (str "tool-" tool)
                   :class chip-base-class
                   :title "Norma enforcement tool"}
            tool))
       (for [rid rule-ids]
         ($ :code {:key (str "rule-" rid)
                   :class (str chip-base-class " font-mono")
                   :title "Norma rule ID"}
            rid)))))

(defui drift-status-pill
  [{:keys [badge]}]
  (let [status (or (:status badge) "unanchored")
        label (get model/drift-label-by-id status status)]
    ($ :span {:class (str badge-base-class " "
                          (get drift-badge-classes status (get drift-badge-classes "unanchored")))
              :title (or (:message badge) label)}
       label
       (when (:rewrap_only badge)
         ($ :span " · rewrap"))
       (when (:outer_churn_suppressed badge)
         ($ :span " · outer-churn suppressed")))))

(defui section-tree-node
  [{:keys [section active-section on-select-section]}]
  (let [sec-id (:id section)
        active? (= sec-id active-section)
        matching (:matching_count section 0)
        total (:total_count section 0)]
    ($ :li
       ($ :button {:type "button"
                   :class (str "flex w-full cursor-pointer items-center justify-between gap-2 rounded-md border px-2 py-1.5 text-left text-xs transition-colors "
                               (if active?
                                 "border-blue-600 bg-blue-50 font-semibold text-blue-700 dark:border-blue-400 dark:bg-blue-950/70 dark:text-blue-200"
                                 "border-transparent text-slate-800 hover:bg-slate-100 dark:text-slate-200 dark:hover:bg-slate-800")
                               (when (zero? matching) " opacity-50"))
                   :aria-pressed (if active? "true" "false")
                   :on-click #(when on-select-section (on-select-section sec-id))}
          ($ :span {:class "truncate"} (or (:title section) sec-id))
          ($ :span {:class "shrink-0 font-mono text-[11px] text-slate-500 dark:text-slate-400"}
             (str matching "/" total)))
       (when (seq (:children section))
         ($ :ul {:class "m-0 mt-1 flex list-none flex-col gap-1 pl-3.5"}
            (for [child (:children section)]
              ($ section-tree-node {:key (:id child)
                                    :section child
                                    :active-section active-section
                                    :on-select-section on-select-section})))))))

(defui item-card
  [{:keys [item pin-cite-cards expanded? diff-mode force-open-pincites?
           on-toggle-expand on-diff-mode-change]}]
  (let [item-id (:id item)
        origin (:origin item)
        origin-label (get model/origin-label-by-id origin origin)
        title (or (:title item) item-id)
        body (or (:body item) (:summary item))
        pin-ids (:pin_cite_ids item)
        drift-badge (:drift_badge item)
        enf-badge (:enforcement_badge item)
        bc-count (count (:reasoning_breadcrumbs item))
        reason-count (+ (count (:maintainer_reasons item))
                        (count (:agent_reasons item))
                        (count (:diverge_notes item)))
        alt-count (count (:rejected_alternatives item))
        has-diff? (boolean (or (map? (:diff drift-badge))
                               (some #(map? (:diff %)) (:citations drift-badge))))
        detail-id (str "derivation-" (str/replace item-id #"[^A-Za-z0-9_-]" "_"))
        detail-hints (cond-> []
                       (pos? bc-count) (conj (str bc-count " hop" (when (> bc-count 1) "s")))
                       (pos? reason-count) (conj (str reason-count " note" (when (> reason-count 1) "s")))
                       (pos? alt-count) (conj (str alt-count " rejected"))
                       has-diff? (conj "diff"))]
    ($ :article {:class (str "rounded-lg border border-l-4 border-slate-200 bg-white p-4 shadow-xs dark:border-slate-800 dark:bg-slate-900 "
                             (get origin-card-border-classes origin (get origin-card-border-classes "uncited")))
                 :data-item-id item-id
                 :data-origin origin
                 :data-enforcement (get enf-badge :mode "prompt_only")
                 :data-drift (get drift-badge :status "unanchored")}
       ($ :header {:class "flex flex-wrap items-start justify-between gap-3"}
          ($ :div {:class "flex flex-wrap items-baseline gap-2"}
             ($ :h3 {:class "m-0 text-sm font-semibold text-slate-900 dark:text-slate-100"} title)
             ($ :code {:class "font-mono text-xs text-slate-500 dark:text-slate-400"} item-id))
          ($ :div {:class "flex flex-wrap items-center gap-1.5"}
             ($ :span {:class (str badge-base-class " "
                                   (get origin-badge-classes origin (get origin-badge-classes "uncited")))}
                origin-label)
             ($ drift-status-pill {:badge drift-badge})
             (when (model/non-blank? (:verification_status item))
               ($ :span {:class chip-base-class}
                  (:verification_status item)))))

       (when (model/non-blank? body)
         ($ :p {:class "mb-2.5 mt-2 whitespace-pre-wrap text-sm text-slate-800 dark:text-slate-200"}
            body))

       ($ :div {:class "flex flex-wrap items-center justify-between gap-3 border-t border-slate-200 pt-2.5 dark:border-slate-800"}
          ($ enforcement-chip-row {:badge enf-badge})
          (when (seq pin-ids)
            ($ :div {:class "flex flex-wrap items-center gap-1.5"
                     :aria-label "Ground pin-cites"}
               ($ :span {:class "text-xs font-semibold text-slate-500 dark:text-slate-400"} "Sources")
               (for [pid pin-ids]
                 ($ pincite/pin-cite-badge {:key pid
                                            :pin-cite-id pid
                                            :card (get pin-cite-cards pid)
                                            :force-open? force-open-pincites?})))))

       ($ :div {:class "mt-2.5"}
          ($ :button {:type "button"
                      :class "inline-flex cursor-pointer items-center gap-1.5 rounded-md border border-slate-200 bg-slate-50 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100 dark:border-slate-700 dark:bg-slate-800 dark:text-slate-200 dark:hover:bg-slate-700"
                      :aria-expanded (if expanded? "true" "false")
                      :aria-controls detail-id
                      :on-click #(when on-toggle-expand (on-toggle-expand item-id))}
             ($ :span {:aria-hidden "true"} (if expanded? "▾" "▸"))
             ($ :span (if expanded? "Hide derivation & diffs" "Inspect derivation & diffs"))
             (when (seq detail-hints)
               ($ :span {:class "text-slate-500 dark:text-slate-400"}
                  (str "(" (str/join " · " detail-hints) ")")))))

       (when expanded?
         ($ :div {:id detail-id
                  :class "mt-3 border-t border-dashed border-slate-300 pt-3 dark:border-slate-700"}
            ($ derivation/derivation-panel {:item item
                                            :diff-mode diff-mode
                                            :on-diff-mode-change on-diff-mode-change}))))))

(defui kpi-tile
  [{:keys [value label tone-class]}]
  ($ :div {:class "flex flex-col rounded-md border border-slate-200 bg-slate-50 px-3 py-2 dark:border-slate-800 dark:bg-slate-800/60"}
     ($ :span {:class (str "text-lg font-bold " (or tone-class "text-slate-900 dark:text-slate-100"))}
        (str value))
     ($ :span {:class "text-xs text-slate-500 dark:text-slate-400"} label)))

(defui summary-header
  [{:keys [view-model projection]}]
  (let [doc (:document view-model)
        title (or (:title doc) (:id doc) "Citena Provenance Viewer")
        desc (:description doc)
        tags (:tags doc)
        summary (:summary view-model)
        ledgers (:ledgers view-model)]
    ($ :header {:class "mb-3.5 rounded-lg border border-slate-200 bg-white p-5 shadow-xs dark:border-slate-800 dark:bg-slate-900"}
       ($ :div {:class "flex flex-wrap items-start justify-between gap-4"}
          ($ :div
             ($ :h1 {:class "m-0 text-xl font-bold text-slate-900 dark:text-slate-100"} title)
             (when (model/non-blank? desc)
               ($ :p {:class "mb-0 mt-1 text-sm text-slate-500 dark:text-slate-400"} desc)))
          (when (seq tags)
            ($ :div {:class "flex flex-wrap gap-1.5"}
               (for [t tags]
                 ($ :span {:key t :class chip-base-class} t)))))
       ($ :div {:class "mt-3.5 grid grid-cols-2 gap-2.5 sm:grid-cols-3 lg:grid-cols-6"
                :aria-label "Catalog overview"}
          ($ kpi-tile {:value (:total-items projection)
                       :label "Total items"})
          ($ kpi-tile {:value (get-in summary [:origin :cited] 0)
                       :label "Cited"
                       :tone-class "text-blue-700 dark:text-blue-300"})
          ($ kpi-tile {:value (get-in summary [:origin :original] 0)
                       :label "Preferences"
                       :tone-class "text-violet-700 dark:text-violet-300"})
          ($ kpi-tile {:value (get-in summary [:origin :uncited] 0)
                       :label "Uncited"
                       :tone-class "text-orange-700 dark:text-orange-300"})
          ($ kpi-tile {:value (+ (get-in summary [:enforcement :blocking] 0)
                                 (get-in summary [:enforcement :advisory] 0))
                       :label "Norma-enforced"
                       :tone-class "text-emerald-700 dark:text-emerald-300"})
          (when (seq ledgers)
            ($ kpi-tile {:value (count ledgers)
                         :label "Ledgers"}))))))

(defui viewer-shell
  "Pure UIx viewer shell suitable for both browser rendering and Node SSR
  testing via `uix.dom.server/render-to-static-markup`."
  [{:keys [view-model initial-state on-state-change force-open-pincites?]}]
  (let [[state set-state!] (uix/use-state (or initial-state model/default-filter-state))
        update-state! (uix/use-callback
                       (fn [f]
                         (set-state! (fn [prev]
                                       (let [next-state (f prev)]
                                         (when on-state-change
                                           (on-state-change next-state))
                                         next-state))))
                       [on-state-change])
        projection (uix/use-memo
                    #(model/project-view view-model state)
                    [view-model state])
        {:keys [window sections empty-catalog? zero-matches?]} projection
        visible-items (:items window)
        pin-cite-cards (or (:pin_cite_cards view-model) {})]
    ($ :div {:class "mx-auto max-w-7xl px-4 pb-12 pt-5 sm:px-6"
             :data-citena-viewer "true"}
       ($ summary-header {:view-model view-model
                          :projection projection})

       ($ filters/filter-bar
          {:state state
           :projection projection
           :on-toggle-origin #(update-state! (fn [s] (model/toggle-origin s %)))
           :on-isolate-origin #(update-state! (fn [s] (model/isolate-origin s %)))
           :on-clear-origins #(update-state! model/clear-origins)
           :on-toggle-enforcement #(update-state! (fn [s] (model/toggle-enforcement s %)))
           :on-toggle-enforced-group #(update-state! model/toggle-enforced-group)
           :on-clear-enforcements #(update-state! model/clear-enforcements)
           :on-toggle-drift #(update-state! (fn [s] (model/toggle-drift s %)))
           :on-clear-drifts #(update-state! model/clear-drifts)
           :on-query-change #(update-state! (fn [s] (model/set-query s %)))
           :on-diff-mode-change #(update-state! (fn [s] (model/set-diff-mode s %)))
           :on-reset #(update-state! model/reset-filters)})

       ($ :div {:class (if (seq sections)
                         "grid grid-cols-1 items-start gap-4 lg:grid-cols-[16.5rem_minmax(0,1fr)]"
                         "grid grid-cols-1 items-start gap-4")}
          (when (seq sections)
            ($ :aside {:class "rounded-lg border border-slate-200 bg-white p-3 shadow-xs lg:sticky lg:top-3 dark:border-slate-800 dark:bg-slate-900"
                       :aria-label "Document sections"}
               ($ :div {:class "mb-2 flex items-center justify-between"}
                  ($ :h2 {:class "m-0 text-xs font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400"}
                     "Sections")
                  (when (:section state)
                    ($ :button {:type "button"
                                :class "cursor-pointer rounded border border-slate-300 px-2 py-0.5 text-xs text-slate-700 hover:bg-slate-100 dark:border-slate-700 dark:text-slate-200 dark:hover:bg-slate-800"
                                :on-click #(update-state! (fn [s] (assoc s :section nil)))}
                       "All")))
               ($ :ul {:class "m-0 flex list-none flex-col gap-1 p-0"}
                  (for [sec sections]
                    ($ section-tree-node {:key (:id sec)
                                          :section sec
                                          :active-section (:section state)
                                          :on-select-section #(update-state! (fn [s] (model/set-section s %)))})))))

          ($ :main {:aria-label "Provenance items"}
             (cond
               empty-catalog?
               ($ :div {:class "rounded-lg border border-slate-200 bg-white px-6 py-8 text-center dark:border-slate-800 dark:bg-slate-900"
                        :data-state "empty-catalog"}
                  ($ :h2 {:class "m-0 text-base font-semibold"} "No provenance items in this view model")
                  ($ :p {:class "mt-2 text-sm text-slate-500 dark:text-slate-400"}
                     "This Citena catalog contains zero claims or rules to display."))

               zero-matches?
               ($ :div {:class "rounded-lg border border-slate-200 bg-white px-6 py-8 text-center dark:border-slate-800 dark:bg-slate-900"
                        :data-state "zero-matches"}
                  ($ :h2 {:class "m-0 text-base font-semibold"} "No matching items")
                  ($ :p {:class "mb-4 mt-2 text-sm text-slate-500 dark:text-slate-400"}
                     "No claims or rules match the current combination of origin, enforcement, drift, section, and search filters.")
                  ($ :button {:type "button"
                              :class "cursor-pointer rounded-md border border-blue-600 bg-blue-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-blue-700"
                              :on-click #(update-state! model/reset-filters)}
                     "Reset all filters"))

               :else
               ($ :div {:class "flex flex-col gap-3"}
                  (for [item visible-items]
                    ($ item-card {:key (:id item)
                                  :item item
                                  :pin-cite-cards pin-cite-cards
                                  :expanded? (contains? (:expanded state) (:id item))
                                  :diff-mode (:diff-mode state)
                                  :force-open-pincites? force-open-pincites?
                                  :on-toggle-expand #(update-state! (fn [s] (model/toggle-expanded s %)))
                                  :on-diff-mode-change #(update-state! (fn [s] (model/set-diff-mode s %)))}))
                  (when (:truncated? window)
                    ($ :div {:class "flex flex-wrap items-center justify-between gap-3 rounded-lg border border-slate-200 bg-white px-4 py-3 dark:border-slate-800 dark:bg-slate-900"
                             :data-state "truncated"}
                       ($ :span {:class "text-xs text-slate-600 dark:text-slate-400"}
                          (str "Showing " (:shown-count window) " of " (:total-count window) " matching items"))
                       ($ :div {:class "flex gap-2"}
                          ($ :button {:type "button"
                                      :class "cursor-pointer rounded-md border border-blue-600 bg-blue-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-blue-700"
                                      :on-click #(update-state! model/show-more)}
                             (str "Show " (min model/default-page-size (:remaining window)) " more"))
                          ($ :button {:type "button"
                                      :class "cursor-pointer rounded-md border border-slate-300 px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-100 dark:border-slate-700 dark:text-slate-200 dark:hover:bg-slate-800"
                                      :on-click #(update-state! (fn [s] (model/show-all s (:total-count window))))}
                             (str "Show all " (:total-count window)))))))))))))

;; ---------------------------------------------------------------------------
;; Browser hydration & URL synchronization shell
;; ---------------------------------------------------------------------------

(defn read-inline-view-model-text
  "Reads raw JSON text from `<script id=\"citena-view-model\" type=\"application/json\">`
  if present in the current document."
  []
  (when (exists? js/document)
    (when-let [el (.getElementById js/document "citena-view-model")]
      (let [txt (.-textContent el)]
        (when (model/non-blank? txt)
          txt)))))

(defn- read-url-filter-state
  []
  (if (exists? js/window)
    (let [loc (.-location js/window)
          raw (if (model/non-blank? (.-hash loc))
                (.-hash loc)
                (.-search loc))]
      (model/query-string->filter-state raw))
    model/default-filter-state))

(defn- write-url-filter-state!
  [state]
  (when (and (exists? js/window) (exists? js/window.history))
    (let [qs (model/filter-state->query-string state)
          target-hash (if (model/non-blank? qs) (str "#" qs) "")
          loc (.-location js/window)
          base (str (.-pathname loc) (.-search loc))]
      (when (not= (.-hash loc) target-hash)
        (.replaceState js/window.history nil "" (str base target-hash))))))

(defui browser-viewer
  []
  (let [inline-text (uix/use-memo (fn [] (read-inline-view-model-text)) [])
        initial-load (uix/use-memo
                      (fn []
                        (if (some? inline-text)
                          (let [parsed (model/parse-view-model-json inline-text)]
                            (if (:ok parsed)
                              {:status :ready :view-model (:ok parsed)}
                              {:status :error :error (:error parsed)}))
                          {:status :loading}))
                      [inline-text])
        [load-state set-load-state!] (uix/use-state initial-load)
        load-status (:status load-state)
        [url-state set-url-state!] (uix/use-state (fn [] (read-url-filter-state)))
        [sync-rev set-sync-rev!] (uix/use-state 0)]

    (uix/use-effect
     (fn []
       (when (= :loading load-status)
         (let [cancelled? (atom false)]
           (-> (js/fetch "./view-model.json" #js {:headers #js {"Accept" "application/json"}})
               (.then (fn [resp]
                        (if (.-ok resp)
                          (.text resp)
                          (js/Promise.reject
                           (js/Error. (str "HTTP " (.-status resp) " loading ./view-model.json"))))))
               (.then (fn [text]
                        (when-not @cancelled?
                          (let [parsed (model/parse-view-model-json text)]
                            (if (:ok parsed)
                              (set-load-state! {:status :ready :view-model (:ok parsed)})
                              (set-load-state! {:status :error :error (:error parsed)}))))))
               (.catch (fn [err]
                         (when-not @cancelled?
                           (set-load-state! {:status :error
                                             :error {:code :view-model/fetch-failed
                                                     :message (or (.-message err) (str err))}})))))
           (fn [] (reset! cancelled? true)))))
     [load-status])

    (uix/use-effect
     (fn []
       (let [on-hash (fn []
                       (set-url-state! (read-url-filter-state))
                       (set-sync-rev! inc))]
         (.addEventListener js/window "hashchange" on-hash)
         (fn []
           (.removeEventListener js/window "hashchange" on-hash))))
     [])

    (case (:status load-state)
      :loading
      ($ :div {:class "mx-auto my-12 max-w-xl rounded-lg border border-slate-200 bg-white p-8 text-center dark:border-slate-800 dark:bg-slate-900"}
         ($ :p {:class "m-0 text-sm text-slate-600 dark:text-slate-300"}
            "Loading Citena view model…"))

      :error
      ($ :div {:class "mx-auto my-12 max-w-xl rounded-lg border border-rose-300 bg-white p-8 text-center dark:border-rose-800 dark:bg-slate-900"
               :role "alert"}
         ($ :h1 {:class "m-0 text-base font-semibold text-rose-700 dark:text-rose-300"}
            "Unable to load Citena view model")
         ($ :p {:class "mt-2 text-sm text-slate-600 dark:text-slate-300"}
            (or (get-in load-state [:error :message]) "Unknown error.")))

      :ready
      ($ viewer-shell {:key sync-rev
                       :view-model (:view-model load-state)
                       :initial-state url-state
                       :on-state-change write-url-filter-state!}))))

(defonce ^:private root-ref (atom nil))

(defn- ensure-mount-node!
  []
  (or (.getElementById js/document "citena-viewer-root")
      (.getElementById js/document "citena-root")
      (.getElementById js/document "app")
      (.getElementById js/document "root")
      (let [el (.createElement js/document "div")]
        (set! (.-id el) "citena-viewer-root")
        (.appendChild (.-body js/document) el)
        el)))

(defn ^:export init!
  "Mounts the Citena interactive viewer onto `#citena-viewer-root`."
  []
  (when (exists? js/document)
    (let [mount! (fn []
                   (let [container (ensure-mount-node!)
                         root (or @root-ref
                                  (let [r (uix.dom/create-root container)]
                                    (reset! root-ref r)
                                    r))]
                     (uix.dom/render-root ($ browser-viewer) root)))]
      (if (= "loading" (.-readyState js/document))
        (.addEventListener js/document "DOMContentLoaded" mount! #js {:once true})
        (mount!)))))
