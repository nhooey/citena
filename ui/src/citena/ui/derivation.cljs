(ns citena.ui.derivation
  "UIx components for expandable multi-hop `reasoning_breadcrumbs` (`relation`
  and reserved `warrant` tags), `:maintainer`/`:agent` `reasons`,
  `diverge_notes`, `rejected_alternatives`, and unified or side-by-side
  `DriftDiff` excerpt diffs."
  (:require
   [citena.ui.model :as model]
   [clojure.string :as str]
   [uix.core :refer [defui $]]))

(defn- redacted-diff?
  [diff-map badge-redacted?]
  (boolean
   (or badge-redacted?
       (= "[redacted-excerpt]" (:diff diff-map))
       (= "[redacted-excerpt]" (:expected diff-map))
       (= "[redacted-excerpt]" (:actual diff-map)))))

(def ^:private diff-line-classes
  {:add "bg-emerald-100 text-emerald-950 dark:bg-emerald-950/60 dark:text-emerald-200"
   :del "bg-rose-100 text-rose-950 dark:bg-rose-950/60 dark:text-rose-200"
   :hunk "bg-blue-50 text-blue-900 dark:bg-blue-950/60 dark:text-blue-200"
   :header "font-semibold text-slate-500 dark:text-slate-400"
   :context "text-slate-800 dark:text-slate-200"})

(def ^:private toggle-base-class
  "cursor-pointer rounded-full border px-2.5 py-0.5 text-xs font-medium")

(def ^:private toggle-active-class
  "border-blue-600 bg-blue-50 font-semibold text-blue-700 dark:border-blue-400 dark:bg-blue-950/70 dark:text-blue-200")

(def ^:private toggle-inactive-class
  "border-slate-300 bg-white text-slate-700 dark:border-slate-700 dark:bg-slate-800 dark:text-slate-200")

(defui drift-diff-view
  [{:keys [diff-map diff-mode title redacted? on-diff-mode-change]}]
  (when (map? diff-map)
    (let [is-redacted? (redacted-diff? diff-map redacted?)
          expected (:expected diff-map)
          actual (:actual diff-map)
          lines (model/parse-unified-diff-lines diff-map)
          side-by-side? (and (= "side-by-side" diff-mode)
                             (or (model/non-blank? expected)
                                 (model/non-blank? actual)))]
      ($ :div {:class "mt-2 overflow-hidden rounded-md border border-slate-200 dark:border-slate-700"}
         ($ :div {:class "flex items-center justify-between gap-2 border-b border-slate-200 bg-slate-50 px-3 py-1.5 dark:border-slate-700 dark:bg-slate-800/80"}
            ($ :span {:class "text-xs font-semibold text-slate-800 dark:text-slate-200"}
               (or title "Excerpt drift diff"))
            (when (and (not is-redacted?) on-diff-mode-change)
              ($ :div {:class "flex gap-1"}
                 ($ :button {:type "button"
                             :class (str toggle-base-class " "
                                         (if (= "unified" diff-mode) toggle-active-class toggle-inactive-class))
                             :on-click #(on-diff-mode-change "unified")}
                    "Unified")
                 ($ :button {:type "button"
                             :class (str toggle-base-class " "
                                         (if (= "side-by-side" diff-mode) toggle-active-class toggle-inactive-class))
                             :on-click #(on-diff-mode-change "side-by-side")}
                    "Side-by-side"))))
         (cond
           is-redacted?
           ($ :div {:class "flex items-center gap-2 px-3 py-2.5 text-xs text-slate-700 dark:text-slate-300"}
              ($ :span {:class "rounded border border-orange-600 bg-orange-100 px-1.5 py-0.5 text-[11px] font-semibold text-orange-800 dark:border-orange-400 dark:bg-orange-950 dark:text-orange-200"}
                 "Redacted diff")
              ($ :span "Private or copyrighted source excerpt diff is withheld."))

           side-by-side?
           ($ :div {:class "grid grid-cols-1 md:grid-cols-2"
                    :data-diff-layout "side-by-side"}
              ($ :div {:class "border-b border-slate-200 bg-rose-50 px-3 py-2 text-rose-950 md:border-r md:border-b-0 dark:border-slate-700 dark:bg-rose-950/50 dark:text-rose-200"}
                 ($ :div {:class "mb-1 text-[11px] font-bold uppercase tracking-wide"} "Pinned excerpt")
                 ($ :pre {:class "m-0 whitespace-pre-wrap font-mono text-xs"} (or expected "")))
              ($ :div {:class "bg-emerald-50 px-3 py-2 text-emerald-950 dark:bg-emerald-950/50 dark:text-emerald-200"}
                 ($ :div {:class "mb-1 text-[11px] font-bold uppercase tracking-wide"} "Current excerpt")
                 ($ :pre {:class "m-0 whitespace-pre-wrap font-mono text-xs"} (or actual ""))))

           (seq lines)
           ($ :pre {:class "m-0 overflow-x-auto py-2 font-mono text-xs"
                    :data-diff-layout "unified"}
              (map-indexed
               (fn [idx {:keys [kind text]}]
                 ($ :div {:key idx
                          :class (str "whitespace-pre-wrap px-3 py-0.5 "
                                      (get diff-line-classes kind (:context diff-line-classes)))}
                    text))
               lines))

           :else nil)))))

(defui warrant-view
  [{:keys [warrant]}]
  (when (map? warrant)
    ($ :div {:class "mt-1.5 flex flex-wrap items-center gap-2 text-xs"}
       ($ :span {:class "inline-flex items-center rounded bg-violet-100 px-2 py-0.5 font-semibold text-violet-800 dark:bg-violet-950/70 dark:text-violet-200"}
          (str "warrant: " (or (:kind warrant) "unspecified")))
       (when (model/non-blank? (:summary warrant))
         ($ :span {:class "text-slate-700 dark:text-slate-300"} (:summary warrant)))
       (when (model/non-blank? (:verifier warrant))
         ($ :span {:class "inline-flex items-center rounded border border-slate-200 bg-white px-1.5 py-0.5 text-[11px] text-slate-700 dark:border-slate-700 dark:bg-slate-900 dark:text-slate-300"}
            (str "verifier: " (:verifier warrant))))
       (when (model/non-blank? (:artifact_sha256 warrant))
         ($ :code {:class "font-mono text-[11px] text-slate-500 dark:text-slate-400"
                   :title (:artifact_sha256 warrant)}
            (str "sha256:" (model/short-sha256 (:artifact_sha256 warrant))))))))

(defui reasons-list
  [{:keys [heading reasons]}]
  (when (seq reasons)
    ($ :div
       ($ :h5 {:class "mb-1 mt-1.5 text-xs font-semibold text-slate-500 dark:text-slate-400"} heading)
       ($ :ul {:class "m-0 list-disc pl-5 text-xs text-slate-800 dark:text-slate-200"}
          (map-indexed
           (fn [idx r]
             ($ :li {:key idx}
                (if (map? r) (:text r) (str r))))
           reasons)))))

(defui rejected-alternatives-list
  [{:keys [alternatives]}]
  (when (seq alternatives)
    ($ :div
       ($ :h5 {:class "mb-1 mt-1.5 text-xs font-semibold text-slate-500 dark:text-slate-400"}
          "Rejected alternatives")
       ($ :ul {:class "m-0 flex list-none flex-col gap-1.5 p-0"}
          (map-indexed
           (fn [idx alt]
             ($ :li {:key idx
                     :class "rounded-md border border-slate-200 bg-slate-50 px-3 py-2 text-xs dark:border-slate-700 dark:bg-slate-800/70"}
                ($ :div {:class "font-semibold text-slate-900 dark:text-slate-100"} (:option alt))
                (when (seq (:reasons alt))
                  ($ :ul {:class "m-0 mt-1 list-disc pl-5 text-slate-700 dark:text-slate-300"}
                     (map-indexed
                      (fn [r-idx r]
                        ($ :li {:key r-idx}
                           (if (map? r) (:text r) (str r))))
                      (:reasons alt))))
                (when (seq (:witness_ids alt))
                  ($ :div {:class "mt-1 text-slate-500 dark:text-slate-400"}
                     "Witnesses: "
                     ($ :code {:class "font-mono"} (str/join ", " (:witness_ids alt)))))))
           alternatives)))))

(defui breadcrumb-step
  [{:keys [bc idx]}]
  (let [maint-reasons (if (seq (:maintainer_reasons bc))
                        (:maintainer_reasons bc)
                        (filterv #(= "maintainer" (model/->str (:audience %))) (:reasons bc)))
        agent-reasons (if (seq (:agent_reasons bc))
                        (:agent_reasons bc)
                        (filterv #(= "agent" (model/->str (:audience %))) (:reasons bc)))]
    ($ :li {:key idx
            :class "rounded-md border border-slate-200 bg-slate-50 p-3 dark:border-slate-700 dark:bg-slate-800/70"}
       ($ :div {:class "flex flex-wrap items-center gap-1.5 text-xs"}
          ($ :span {:class "font-mono text-[11px] text-slate-500 dark:text-slate-400"}
             (str "hop " (:depth bc)))
          ($ :code {:class "font-mono font-semibold text-slate-900 dark:text-slate-100"} (:from bc))
          ($ :span {:class "text-slate-400" :aria-hidden "true"} "→")
          ($ :code {:class "font-mono font-semibold text-slate-900 dark:text-slate-100"} (:to bc))
          (when (model/non-blank? (:relation bc))
            ($ :span {:class "inline-flex items-center rounded border border-blue-600 bg-blue-50 px-1.5 py-0.5 font-mono text-[11px] text-blue-700 dark:border-blue-400 dark:bg-blue-950/60 dark:text-blue-200"}
               (:relation bc)))
          (when (model/non-blank? (:target_kind bc))
            ($ :span {:class "inline-flex items-center rounded border border-slate-200 bg-white px-1.5 py-0.5 text-[11px] text-slate-600 dark:border-slate-700 dark:bg-slate-900 dark:text-slate-300"}
               (:target_kind bc)))
          (when (:redacted bc)
            ($ :span {:class "inline-flex items-center rounded border border-orange-600 bg-orange-100 px-1.5 py-0.5 text-[11px] font-semibold text-orange-800 dark:border-orange-400 dark:bg-orange-950 dark:text-orange-200"}
               "Redacted")))
       ($ warrant-view {:warrant (:warrant bc)})
       ($ reasons-list {:heading "Maintainer rationale" :reasons maint-reasons})
       ($ reasons-list {:heading "Agent rationale" :reasons agent-reasons})
       (when (seq (:diverge_notes bc))
         ($ :div
            ($ :h5 {:class "mb-1 mt-1.5 text-xs font-semibold text-slate-500 dark:text-slate-400"}
               "Divergence notes")
            ($ :ul {:class "m-0 list-disc pl-5 text-xs text-slate-800 dark:text-slate-200"}
               (map-indexed (fn [n-idx note] ($ :li {:key n-idx} note))
                            (:diverge_notes bc)))))
       ($ rejected-alternatives-list {:alternatives (:rejected_alternatives bc)}))))

(defui derivation-panel
  [{:keys [item diff-mode on-diff-mode-change]}]
  (let [breadcrumbs (:reasoning_breadcrumbs item)
        maint (:maintainer_reasons item)
        agent (:agent_reasons item)
        diverge (:diverge_notes item)
        alts (:rejected_alternatives item)
        drift-badge (:drift_badge item)
        cit-diffs (filterv #(map? (:diff %)) (:citations drift-badge))
        primary-diff (:diff drift-badge)
        has-any? (or (seq breadcrumbs)
                     (seq maint)
                     (seq agent)
                     (seq diverge)
                     (seq alts)
                     (map? primary-diff)
                     (seq cit-diffs))]
    ($ :div {:class "flex flex-col gap-3.5"}
       (when-not has-any?
         ($ :p {:class "m-0 text-xs text-slate-500 dark:text-slate-400"}
            "No derivation breadcrumbs, rationale notes, or excerpt diffs recorded for this item."))

       (when (seq breadcrumbs)
         ($ :div
            ($ :h4 {:class "mb-2 mt-0 text-xs font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400"}
               "Derivation chain")
            ($ :ol {:class "m-0 flex list-none flex-col gap-2 p-0"}
               (map-indexed (fn [idx bc]
                              ($ breadcrumb-step {:key idx :idx idx :bc bc}))
                            breadcrumbs))))

       (when (or (seq maint) (seq agent) (seq diverge))
         ($ :div {:class "flex flex-col gap-2"}
            ($ reasons-list {:heading "Maintainer reasons" :reasons maint})
            ($ reasons-list {:heading "Agent reasons" :reasons agent})
            (when (seq diverge)
              ($ :div
                 ($ :h5 {:class "mb-1 mt-1.5 text-xs font-semibold text-slate-500 dark:text-slate-400"}
                    "Divergence notes")
                 ($ :ul {:class "m-0 list-disc pl-5 text-xs text-slate-800 dark:text-slate-200"}
                    (map-indexed (fn [idx note] ($ :li {:key idx} note))
                                 diverge))))))

       (when (seq alts)
         ($ :div
            ($ rejected-alternatives-list {:alternatives alts})))

       (cond
         (seq cit-diffs)
         ($ :div
            ($ :h4 {:class "mb-2 mt-0 text-xs font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400"}
               "Citation excerpt diffs")
            (map-indexed
             (fn [idx cd]
               ($ drift-diff-view {:key (or (:citation_id cd) (:source_id cd) idx)
                                   :title (str (:source_id cd) " (" (get model/drift-label-by-id (:status cd) (:status cd)) ")")
                                   :diff-map (:diff cd)
                                   :diff-mode diff-mode
                                   :redacted? (boolean (or (:redacted cd) (:redacted drift-badge)))
                                   :on-diff-mode-change on-diff-mode-change}))
             cit-diffs))

         (map? primary-diff)
         ($ :div
            ($ drift-diff-view {:title (str "Excerpt diff (" (get model/drift-label-by-id (:status drift-badge) (:status drift-badge)) ")")
                                :diff-map primary-diff
                                :diff-mode diff-mode
                                :redacted? (boolean (:redacted drift-badge))
                                :on-diff-mode-change on-diff-mode-change}))))))
