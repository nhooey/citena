(ns citena.ui.pincite
  "UIx components for keyboard-accessible ground pin-cite badges and hover/focus
  popover cards displaying W3C Web Annotation selectors (`TextQuoteSelector`,
  `RangeSelector`, `CssSelector`), SHA-256 kernel digests, and Memento Robust
  Links."
  (:require
   [citena.ui.model :as model]
   [clojure.string :as str]
   [uix.core :as uix :refer [defui $]]))

(defn- format-authors-year
  [card]
  (let [authors (:authors card)
        year (:year card)
        author-str (when (seq authors) (str/join ", " authors))]
    (cond
      (and author-str year) (str author-str " (" year ")")
      author-str author-str
      year (str year)
      :else nil)))

(def ^:private exact-mark-class
  "rounded bg-amber-100 px-1 font-semibold text-slate-950 dark:bg-amber-900/60 dark:text-amber-100")

(def ^:private affix-class
  "text-slate-500 dark:text-slate-400")

(defui text-quote-view
  [{:keys [span excerpt redacted?]}]
  (let [span-type (:type span)
        exact (:exact span)
        prefix (:prefix span)
        suffix (:suffix span)
        start-sel (:startSelector span)
        end-sel (:endSelector span)]
    (cond
      redacted?
      ($ :div {:class "flex items-center gap-2 rounded border-l-4 border-orange-600 bg-orange-50 px-3 py-2 text-xs dark:border-orange-400 dark:bg-orange-950/40"}
         ($ :span {:class "rounded border border-orange-600 bg-orange-100 px-1.5 py-0.5 text-[11px] font-semibold text-orange-800 dark:border-orange-400 dark:bg-orange-950 dark:text-orange-200"}
            "Redacted excerpt")
         ($ :code {:class "font-mono text-slate-700 dark:text-slate-200"}
            (or excerpt exact "[redacted-excerpt]")))

      (model/non-blank? exact)
      ($ :blockquote {:class "m-0 rounded border-l-4 border-blue-600 bg-slate-50 px-3 py-2 text-xs leading-relaxed dark:border-blue-400 dark:bg-slate-800/70"
                      :data-selector-type (or span-type "TextQuoteSelector")}
         (when (model/non-blank? prefix)
           ($ :span {:class affix-class} prefix))
         ($ :mark {:class exact-mark-class
                   :data-quote-exact "true"}
            exact)
         (when (model/non-blank? suffix)
           ($ :span {:class affix-class} suffix)))

      (and (map? start-sel) (map? end-sel))
      ($ :blockquote {:class "m-0 rounded border-l-4 border-blue-600 bg-slate-50 px-3 py-2 text-xs leading-relaxed dark:border-blue-400 dark:bg-slate-800/70"
                      :data-selector-type (or span-type "RangeSelector")}
         (when (model/non-blank? (:prefix start-sel))
           ($ :span {:class affix-class} (:prefix start-sel)))
         ($ :mark {:class exact-mark-class
                   :data-quote-exact "true"}
            (:exact start-sel))
         ($ :span {:class "px-1 text-slate-400"} " … ")
         ($ :mark {:class exact-mark-class
                   :data-quote-exact "true"}
            (:exact end-sel))
         (when (model/non-blank? (:suffix end-sel))
           ($ :span {:class affix-class} (:suffix end-sel))))

      (model/non-blank? excerpt)
      ($ :blockquote {:class "m-0 rounded border-l-4 border-blue-600 bg-slate-50 px-3 py-2 text-xs leading-relaxed dark:border-blue-400 dark:bg-slate-800/70"}
         ($ :mark {:class exact-mark-class
                   :data-quote-exact "true"}
            excerpt))

      :else nil)))

(defui container-address-view
  [{:keys [container path]}]
  (let [c-kind (:kind container)
        c-type (:type container)
        c-value (:value container)
        heading-path (:heading_path container)
        excludes (:exclude container)
        occurrence (:occurrence container)]
    (when (or (model/non-blank? path) (map? container))
      ($ :dl {:class "m-0 flex flex-col gap-1 text-xs"}
         (when (model/non-blank? path)
           ($ :div {:class "flex gap-2"}
              ($ :dt {:class "min-w-24 font-semibold text-slate-500 dark:text-slate-400"} "Path")
              ($ :dd {:class "m-0 break-words"} ($ :code {:class "font-mono"} path))))
         (when (model/non-blank? c-value)
           ($ :div {:class "flex gap-2"}
              ($ :dt {:class "min-w-24 font-semibold text-slate-500 dark:text-slate-400"}
                 (or c-type (str "Container (" c-kind ")")))
              ($ :dd {:class "m-0 break-words"}
                 ($ :code {:class "font-mono"} c-value)
                 (when (some? occurrence)
                   ($ :span {:class "ml-1 text-slate-500 dark:text-slate-400"} (str "#" occurrence))))))
         (when (seq heading-path)
           ($ :div {:class "flex gap-2"}
              ($ :dt {:class "min-w-24 font-semibold text-slate-500 dark:text-slate-400"} "Heading path")
              ($ :dd {:class "m-0 break-words"} ($ :code {:class "font-mono"} (str/join " > " heading-path)))))
         (when (seq excludes)
           ($ :div {:class "flex gap-2"}
              ($ :dt {:class "min-w-24 font-semibold text-slate-500 dark:text-slate-400"} "Excluded CSS")
              ($ :dd {:class "m-0 break-words"} ($ :code {:class "font-mono"} (str/join ", " excludes)))))))))

(def ^:private digest-fields
  [[:quote_sha256 "Quote"]
   [:container_norm_sha256 "Container norm"]
   [:container_exact_sha256 "Container exact"]
   [:file_sha256 "File"]])

(defui digest-list
  [{:keys [hashes]}]
  (let [present (keep (fn [[k label]]
                        (when-let [d (get hashes k)]
                          {:key (name k) :label label :full d :short (model/short-sha256 d)}))
                      digest-fields)]
    (when (seq present)
      ($ :div
         ($ :div {:class "mb-1 text-[11px] font-semibold uppercase tracking-wider text-slate-500 dark:text-slate-400"}
            "SHA-256 kernel digests")
         ($ :ul {:class "m-0 grid list-none grid-cols-1 gap-1 p-0 text-[11px] sm:grid-cols-2"}
            (for [{:keys [key label full short]} present]
              ($ :li {:key key
                      :class "flex items-center justify-between gap-2 rounded bg-slate-100 px-2 py-1 dark:bg-slate-800"}
                 ($ :span {:class "text-slate-500 dark:text-slate-400"} label)
                 ($ :code {:class "font-mono text-slate-800 dark:text-slate-200"
                           :title full}
                    (str "sha256:" short)))))))))

(defui robust-links-actions
  [{:keys [url version-url version-date redacted?]}]
  (let [safe-live (when-not redacted? (model/safe-http-url url))
        safe-ver (when-not redacted? (model/safe-http-url version-url))
        robust-attrs (cond-> {}
                       safe-live (assoc :data-originalurl safe-live)
                       safe-ver (assoc :data-versionurl safe-ver)
                       (model/non-blank? version-date) (assoc :data-versiondate version-date))
        link-class "inline-flex items-center rounded border border-blue-600 bg-blue-50 px-2.5 py-1 text-xs font-semibold text-blue-700 no-underline hover:underline dark:border-blue-400 dark:bg-blue-950/60 dark:text-blue-200"]
    (when (or safe-live safe-ver (model/non-blank? version-date))
      ($ :div {:class "flex flex-wrap items-center gap-2"}
         (when safe-live
           ($ :a (merge {:class link-class
                         :href safe-live
                         :target "_blank"
                         :rel "noopener noreferrer"}
                        robust-attrs)
              "Live source"))
         (when safe-ver
           ($ :a (merge {:class link-class
                         :href safe-ver
                         :target "_blank"
                         :rel "noopener noreferrer"}
                        robust-attrs)
              (if (model/non-blank? version-date)
                (str "Archived snapshot (" version-date ")")
                "Archived snapshot")))
         (when (and (not safe-ver) (model/non-blank? version-date))
           ($ :span {:class "text-xs text-slate-500 dark:text-slate-400"}
              (str "Version date: " version-date)))))))

(defui pin-cite-popover
  [{:keys [popover-id card on-close]}]
  (let [redacted? (boolean (or (:redacted card) (:private card)))
        title (or (:title card) (:source_id card) (:pin_cite_id card))
        byline (format-authors-year card)
        span (or (:span card) (get-in card [:container :refinedBy]))]
    ($ :div {:id popover-id
             :class "absolute left-0 top-full z-30 mt-1.5 flex w-[min(29rem,88vw)] flex-col gap-2.5 rounded-lg border border-slate-300 bg-white p-3.5 shadow-xl dark:border-slate-700 dark:bg-slate-900"
             :role "dialog"
             :aria-label (str "Pin-cite details for " title)}
       ($ :div {:class "flex items-start justify-between gap-2"}
          ($ :div
             ($ :div {:class "text-sm font-bold text-slate-900 dark:text-slate-100"} title)
             (when byline
               ($ :div {:class "text-xs text-slate-500 dark:text-slate-400"} byline)))
          ($ :div {:class "flex items-center gap-1.5"}
             (when (:kind card)
               ($ :span {:class "inline-flex items-center rounded border border-slate-200 bg-slate-100 px-1.5 py-0.5 text-[11px] text-slate-700 dark:border-slate-700 dark:bg-slate-800 dark:text-slate-200"}
                  (:kind card)))
             (when redacted?
               ($ :span {:class "inline-flex items-center rounded border border-orange-600 bg-orange-100 px-1.5 py-0.5 text-[11px] font-semibold text-orange-800 dark:border-orange-400 dark:bg-orange-950 dark:text-orange-200"}
                  "Redacted"))
             (when on-close
               ($ :button {:type "button"
                           :class "inline-flex h-6 w-6 cursor-pointer items-center justify-center rounded border border-slate-300 bg-slate-100 text-sm leading-none text-slate-700 hover:bg-slate-200 dark:border-slate-700 dark:bg-slate-800 dark:text-slate-200"
                           :aria-label "Close pin-cite card"
                           :on-click on-close}
                  "×"))))

       ($ text-quote-view {:span span
                           :excerpt (:excerpt card)
                           :redacted? redacted?})

       ($ container-address-view {:container (:container card)
                                  :path (:path card)})

       ($ digest-list {:hashes (:hashes card)})

       ($ robust-links-actions {:url (:url card)
                                :version-url (:version_url card)
                                :version-date (:version_date card)
                                :redacted? redacted?}))))

(defui pin-cite-badge
  [{:keys [pin-cite-id card force-open?]}]
  (let [[hovered? set-hovered!] (uix/use-state false)
        [focused? set-focused!] (uix/use-state false)
        [pinned? set-pinned!] (uix/use-state false)
        container-ref (uix/use-ref nil)
        open? (boolean (or force-open? hovered? focused? pinned?))
        redacted? (boolean (or (:redacted card) (:private card)))
        label (or (:title card) (:source_id card) pin-cite-id)
        popover-id (str "pincite-" (str/replace (or pin-cite-id "unknown") #"[^A-Za-z0-9_-]" "_"))
        trigger-tone (if redacted?
                       "border-orange-600 bg-orange-100 text-orange-800 dark:border-orange-400 dark:bg-orange-950/60 dark:text-orange-200"
                       "border-blue-600 bg-blue-100 text-blue-800 dark:border-blue-400 dark:bg-blue-950/60 dark:text-blue-200")]
    ($ :span {:ref container-ref
              :class "relative inline-block"
              :on-mouse-enter #(set-hovered! true)
              :on-mouse-leave #(set-hovered! false)
              :on-focus #(set-focused! true)
              :on-blur (fn [e]
                         (let [node @container-ref
                               related (.-relatedTarget e)]
                           (when-not (and node related (.contains node related))
                             (set-focused! false))))
              :on-key-down (fn [e]
                             (when (= "Escape" (.-key e))
                               (set-hovered! false)
                               (set-focused! false)
                               (set-pinned! false)))}
       ($ :button {:type "button"
                   :class (str "inline-flex cursor-pointer items-center gap-1.5 rounded-md border px-2 py-0.5 text-xs font-semibold "
                               trigger-tone)
                   :aria-expanded (if open? "true" "false")
                   :aria-controls popover-id
                   :on-click #(set-pinned! not)}
          ($ :span label)
          (when redacted?
            ($ :span {:class "text-[10px] uppercase tracking-wide"
                      :aria-label "Redacted witness"}
               "redacted")))
       (when (and open? (map? card))
         ($ pin-cite-popover {:popover-id popover-id
                              :card card
                              :on-close (fn []
                                          (set-hovered! false)
                                          (set-focused! false)
                                          (set-pinned! false))})))))
