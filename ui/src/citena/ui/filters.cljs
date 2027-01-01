(ns citena.ui.filters
  "UIx components for combinational Origin, Norma Enforcement, 4-state Drift,
  and full-text search filters styled with Tailwind CSS utilities."
  (:require
   [citena.ui.model :as model]
   [uix.core :refer [defui $]]))

(def ^:private pill-base-class
  "inline-flex cursor-pointer items-center gap-1.5 rounded-full border px-2.5 py-1 text-xs font-medium transition-colors")

(def ^:private pill-active-class
  "border-blue-600 bg-blue-50 font-semibold text-blue-700 dark:border-blue-400 dark:bg-blue-950/70 dark:text-blue-200")

(def ^:private pill-inactive-class
  "border-slate-300 bg-slate-100 text-slate-700 hover:border-slate-400 hover:bg-slate-200/70 dark:border-slate-700 dark:bg-slate-800 dark:text-slate-200 dark:hover:border-slate-500")

(def ^:private group-label-class
  "min-w-24 text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400")

(defui pill-button
  [{:keys [active? label count title on-click on-isolate]}]
  ($ :button
     {:type "button"
      :class (str pill-base-class " " (if active? pill-active-class pill-inactive-class))
      :aria-pressed (if active? "true" "false")
      :title (or title label)
      :on-click (fn [e]
                  (if (and on-isolate (.-shiftKey e))
                    (on-isolate)
                    (when on-click (on-click))))}
     ($ :span label)
     (when (some? count)
       ($ :span {:class "rounded-full bg-slate-900/10 px-1.5 py-0.5 font-mono text-[11px] leading-none dark:bg-white/10"}
          (str count)))))

(defui filter-bar
  [{:keys [state projection on-toggle-origin on-isolate-origin on-clear-origins
           on-toggle-enforcement on-toggle-enforced-group on-clear-enforcements
           on-toggle-drift on-clear-drifts on-query-change on-diff-mode-change
           on-reset]}]
  (let [{:keys [origins enforcements drifts query diff-mode]} state
        {:keys [facet-counts filtered-count total-items active-filters]} projection
        origin-counts (:origin facet-counts)
        enf-counts (:enforcement facet-counts)
        drift-counts (:drift facet-counts)
        enforced-active? (= model/enforced-modes enforcements)]
    ($ :section {:class "mb-4 flex flex-col gap-3 rounded-lg border border-slate-200 bg-white p-4 shadow-xs dark:border-slate-800 dark:bg-slate-900"
                 :aria-label "Provenance filters"}
       ($ :div {:class "flex flex-wrap items-center gap-3"}
          ($ :label {:class "min-w-64 flex-1"
                     :html-for "citena-search-input"}
             ($ :span {:class "sr-only"} "Search claims, rules, and citations")
             ($ :input {:id "citena-search-input"
                        :type "search"
                        :class "w-full rounded-md border border-slate-300 bg-white px-3 py-1.5 text-sm text-slate-900 placeholder:text-slate-400 dark:border-slate-700 dark:bg-slate-950 dark:text-slate-100 dark:placeholder:text-slate-500"
                        :placeholder "Search claims, rule IDs, sources, tools, or quotes…"
                        :value (or query "")
                        :on-change (fn [e]
                                     (when on-query-change
                                       (on-query-change (.. e -target -value))))}))
          ($ :div {:class "inline-flex items-center gap-1.5"
                   :role "group"
                   :aria-label "Diff display mode"}
             ($ :span {:class "text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400"}
                "Diff")
             ($ :button {:type "button"
                         :class (str pill-base-class " "
                                     (if (= "unified" diff-mode) pill-active-class pill-inactive-class))
                         :aria-pressed (if (= "unified" diff-mode) "true" "false")
                         :on-click #(when on-diff-mode-change (on-diff-mode-change "unified"))}
                "Unified")
             ($ :button {:type "button"
                         :class (str pill-base-class " "
                                     (if (= "side-by-side" diff-mode) pill-active-class pill-inactive-class))
                         :aria-pressed (if (= "side-by-side" diff-mode) "true" "false")
                         :on-click #(when on-diff-mode-change (on-diff-mode-change "side-by-side"))}
                "Side-by-side"))
          ($ :div {:class "ml-auto inline-flex items-center gap-2.5"
                   :aria-live "polite"}
             ($ :span {:class "text-xs font-semibold text-slate-500 dark:text-slate-400"}
                (str filtered-count " / " total-items " shown"))
             (when (pos? active-filters)
               ($ :button {:type "button"
                           :class "cursor-pointer rounded-md border border-slate-300 px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100 dark:border-slate-700 dark:text-slate-200 dark:hover:bg-slate-800"
                           :on-click #(when on-reset (on-reset))}
                  (str "Reset filters (" active-filters ")")))))

       ($ :div {:class "flex flex-col gap-2"}
          ($ :div {:class "flex flex-wrap items-center gap-1.5"
                   :role "group"
                   :aria-label "Origin filter"}
             ($ :span {:class group-label-class} "Origin")
             ($ pill-button {:active? (empty? origins)
                             :label "All"
                             :on-click on-clear-origins})
             (for [{:keys [id label description]} model/origin-specs]
               ($ pill-button {:key id
                               :active? (contains? origins id)
                               :label label
                               :count (get origin-counts id 0)
                               :title (str description " (Shift+click to isolate)")
                               :on-click #(when on-toggle-origin (on-toggle-origin id))
                               :on-isolate #(when on-isolate-origin (on-isolate-origin id))})))

          ($ :div {:class "flex flex-wrap items-center gap-1.5"
                   :role "group"
                   :aria-label "Enforcement filter"}
             ($ :span {:class group-label-class} "Enforcement")
             ($ pill-button {:active? (empty? enforcements)
                             :label "All"
                             :on-click on-clear-enforcements})
             ($ pill-button {:active? enforced-active?
                             :label "Norma-enforced"
                             :count (:enforced_total facet-counts 0)
                             :title "Toggle blocking and advisory norma-enforced rules"
                             :on-click on-toggle-enforced-group})
             (for [{:keys [id label description]} model/enforcement-specs]
               ($ pill-button {:key id
                               :active? (contains? enforcements id)
                               :label label
                               :count (get enf-counts id 0)
                               :title description
                               :on-click #(when on-toggle-enforcement (on-toggle-enforcement id))})))

          ($ :div {:class "flex flex-wrap items-center gap-1.5"
                   :role "group"
                   :aria-label "Drift filter"}
             ($ :span {:class group-label-class} "Drift")
             ($ pill-button {:active? (empty? drifts)
                             :label "All"
                             :on-click on-clear-drifts})
             (for [{:keys [id label]} model/drift-specs]
               ($ pill-button {:key id
                               :active? (contains? drifts id)
                               :label label
                               :count (get drift-counts id 0)
                               :on-click #(when on-toggle-drift (on-toggle-drift id))})))))))
