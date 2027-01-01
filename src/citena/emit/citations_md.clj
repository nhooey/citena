(ns citena.emit.citations-md
  "Pure GitHub-native Markdown (`CITATIONS.md` / `EVIDENCE.md`) projection
  emitter consuming strictly validated `:citena/ViewModel` data structures.

  Performs zero filesystem, clock, or network I/O and never re-reads raw source
  bytes or `citena.epistemic.graph`. Preserves `citena.privacy` redactions when
  `:show-private` is `false` (default) and formats output to satisfy GFM,
  `rumdl`, and `markdown-sentence-per-line`."
  (:require
   [citena.defaults :as defaults]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private origin-specs
  [{:origin :cited
    :heading "Cited engineering advice"
    :anchor "cited-engineering-advice"}
   {:origin :original
    :heading "Personal preferences"
    :anchor "personal-preferences"}
   {:origin :uncited
    :heading "Uncited rules"
    :anchor "uncited-rules"}])

(def ^:private drift-specs
  [{:status :fresh :label "Fresh"}
   {:status :ambient_update :label "Ambient update"}
   {:status :context_drift :label "Context drift"}
   {:status :quote_drift :label "Quote drift"}
   {:status :unanchored :label "Unanchored"}])

(def ^:private enforcement-specs
  [{:mode :blocking :label "Blocking"}
   {:mode :advisory :label "Advisory"}
   {:mode :prompt_only :label "Prompt-only"}])

(def ^:private drifted-statuses
  #{:context_drift :quote_drift})

;; ---------------------------------------------------------------------------
;; Pure string, GFM table, link, HTML, and sentence-per-line formatting helpers
;; ---------------------------------------------------------------------------

(defn- non-blank?
  [s]
  (and (string? s) (not (string/blank? s))))

(defn- normalize-inline
  [s]
  (when (non-blank? s)
    (-> s
        (string/replace #"[\r\n\t ]+" " ")
        string/trim)))

(defn- normalize-heading
  [s]
  (when-let [clean (normalize-inline s)]
    (let [stripped (string/replace clean #"[.:!?;,\s]+$" "")]
      (if (string/blank? stripped) clean stripped))))

(defn- escape-html
  [s]
  (-> (str s)
      (string/replace "&" "&amp;")
      (string/replace "<" "&lt;")
      (string/replace ">" "&gt;")))

(defn- longest-backtick-run
  [s]
  (reduce (fn [mx m] (max mx (count m)))
          0
          (re-seq #"`+" (str s))))

(defn- code-span
  [s]
  (let [text (str s)
        delim (apply str (repeat (inc (longest-backtick-run text)) "`"))
        pad? (or (string/starts-with? text "`")
                 (string/ends-with? text "`")
                 (and (string/starts-with? text " ")
                      (string/ends-with? text " ")
                      (not (string/blank? text))))]
    (if pad?
      (str delim " " text " " delim)
      (str delim text delim))))

(defn- escape-table-pipes
  [s]
  (string/replace (str s) "|" "\\|"))

(defn- table-cell
  [s]
  (if-let [clean (normalize-inline s)]
    (escape-table-pipes clean)
    "—"))

(defn- table-code-cell
  [s]
  (if-let [clean (normalize-inline s)]
    (escape-table-pipes (code-span clean))
    "—"))

(defn- escape-link-label
  [s]
  (-> (or (normalize-inline s) "")
      (string/replace "[" "\\[")
      (string/replace "]" "\\]")))

(defn- format-link-dest
  [url]
  (if (or (string/includes? url " ")
          (string/includes? url "(")
          (string/includes? url ")"))
    (str "<" url ">")
    url))

(defn- md-link
  [label url]
  (str "[" (escape-link-label label) "](" (format-link-dest url) ")"))

(defn- fenced-code-block
  [lang body]
  (let [text (str body)
        fence (apply str (repeat (max 3 (inc (longest-backtick-run text))) "`"))
        normalized (if (string/ends-with? text "\n") text (str text "\n"))]
    (str fence (or lang "") "\n" normalized fence)))

(defn- format-details
  [summary-html body-md]
  (str "<details>\n"
       "<summary>" summary-html "</summary>\n\n"
       body-md "\n\n"
       "</details>"))

(defn- pluralize
  [n singular plural]
  (if (= 1 n) singular plural))

(defn- public-http-url?
  [s]
  (and (non-blank? s)
       (boolean (re-find #"^https?://\S+$" (string/trim s)))))

;; ---------------------------------------------------------------------------
;; Defensive privacy handling (preserves view-model.json redactions)
;; ---------------------------------------------------------------------------

(defn- privacy-placeholders
  []
  (let [cfg (defaults/section :privacy)]
    {:path-placeholder (or (:redacted_path_placeholder cfg) "[redacted-local-file]")
     :excerpt-placeholder (or (:redacted_excerpt_placeholder cfg) "[redacted-excerpt]")}))

(defn- card-redacted?
  [card show-private?]
  (boolean
   (or (true? (:redacted card))
       (and (not show-private?)
            (privacy/private-witness? card)))))

(defn- collect-private-scrub-targets
  [pin-cite-cards show-private?]
  (if show-private?
    []
    (->> (vals pin-cite-cards)
         (filter #(or (true? (:redacted %)) (privacy/private-witness? %)))
         (mapcat (fn [card]
                   (keep (fn [v]
                           (when (and (non-blank? v)
                                      (not= v "[redacted-local-file]")
                                      (not= v "[redacted-excerpt]"))
                             v))
                         [(:path card)
                          (:url card)
                          (:version_url card)
                          (get-in card [:work :url])])))
         distinct
         (sort-by (fn [s] [(- (count s)) s]))
         vec)))

;; ---------------------------------------------------------------------------
;; Pin-cite card & W3C quote context projection
;; ---------------------------------------------------------------------------

(defn- normalize-quote-fragment
  [s trim-left? trim-right?]
  (when (string? s)
    (let [collapsed (string/replace s #"[\r\n\t ]+" " ")
          t1 (if trim-left? (string/triml collapsed) collapsed)
          t2 (if trim-right? (string/trimr t1) t1)]
      (when (pos? (count t2))
        t2))))

(defn- escape-bold-inner
  [s]
  (string/replace s "*" "\\*"))

(defn- extract-span
  [card]
  (or (:span card)
      (get-in card [:container :refinedBy])))

(defn- format-w3c-quote-context
  [card redacted? excerpt-placeholder]
  (if redacted?
    (when (or (some? (:excerpt card))
              (some? (extract-span card)))
      excerpt-placeholder)
    (let [span (extract-span card)]
      (cond
        (and (map? span) (non-blank? (:exact span)))
        (let [raw-exact (string/replace (:exact span) #"[\r\n\t ]+" " ")
              lead-space (when (string/starts-with? raw-exact " ") " ")
              trail-space (when (string/ends-with? raw-exact " ") " ")
              exact-trimmed (string/trim raw-exact)
              prefix (normalize-quote-fragment (:prefix span) true false)
              suffix (normalize-quote-fragment (:suffix span) false true)]
          (if (or (non-blank? prefix) (non-blank? suffix))
            (str (when (non-blank? prefix) (str "…" prefix))
                 (or lead-space "")
                 "**" (escape-bold-inner exact-trimmed) "**"
                 (or trail-space "")
                 (when (non-blank? suffix) (str suffix "…")))
            exact-trimmed))

        (and (map? span)
             (non-blank? (get-in span [:startSelector :exact]))
             (non-blank? (get-in span [:endSelector :exact])))
        (or (normalize-inline (:excerpt card))
            (str (normalize-inline (get-in span [:startSelector :exact]))
                 " ... "
                 (normalize-inline (get-in span [:endSelector :exact]))))

        (non-blank? (:excerpt card))
        (normalize-inline (:excerpt card))

        :else nil))))

(defn- format-container-locator
  [container]
  (when (map? container)
    (case (:kind container)
      :css (when (non-blank? (:value container))
             (str "CSS " (code-span (normalize-inline (:value container)))))
      :heading_section (when (seq (:heading_path container))
                         (str "section " (code-span (string/join " / " (:heading_path container)))))
      :json_pointer (when (string? (:pointer container))
                      (str "JSON pointer " (code-span (:pointer container))))
      (:paragraph :list_item :blockquote :fenced_code :table)
      (str (name (:kind container))
           (when (some? (:index container)) (str " #" (:index container))))
      nil)))

(defn- project-pin-cite-card
  [pin-cite-id card {:keys [show-private? path-placeholder excerpt-placeholder]}]
  (let [redacted? (card-redacted? card show-private?)
        raw-title (or (normalize-inline (:title card))
                      (normalize-inline (get-in card [:work :title]))
                      (:source_id card)
                      pin-cite-id)
        raw-url (when-not redacted?
                  (or (:url card) (get-in card [:work :url])))
        url (when (and (not redacted?)
                       (not= raw-url path-placeholder)
                       (public-http-url? raw-url))
              (string/trim raw-url))
        raw-ver-url (when-not redacted? (:version_url card))
        version-url (when (and (not redacted?)
                               (not= raw-ver-url path-placeholder)
                               (public-http-url? raw-ver-url))
                      (string/trim raw-ver-url))
        version-date (normalize-inline (:version_date card))
        authors (when (seq (:authors card))
                  (mapv normalize-inline (:authors card)))
        year (:year card)
        path (cond
               redacted? nil
               (and (non-blank? (:path card)) (not= (:path card) path-placeholder))
               (normalize-inline (:path card))
               :else nil)
        locator (format-container-locator (:container card))
        quote-ctx (format-w3c-quote-context card redacted? excerpt-placeholder)]
    (medley/assoc-some
     {:pin_cite_id pin-cite-id
      :source_id (or (:source_id card) pin-cite-id)
      :title raw-title
      :redacted? redacted?}
     :witness_id (:witness_id card)
     :kind (:kind card)
     :work_id (:work_id card)
     :url url
     :version_url version-url
     :version_date version-date
     :authors authors
     :year year
     :path path
     :locator locator
     :quote_context quote-ctx)))

(defn- render-pin-cite-link
  [{:keys [title url version_url version_date redacted?]}]
  (let [primary (if url
                  (md-link title url)
                  (escape-link-label title))
        snapshot (cond
                   (and version_url version_date)
                   (str " (" (md-link (str "archived " version_date) version_url) ")")

                   version_url
                   (str " (" (md-link "archived snapshot" version_url) ")")

                   (and version_date redacted?)
                   (str " (" version_date ", redacted)")

                   version_date
                   (str " (" version_date ")")

                   redacted?
                   " (redacted)"

                   :else "")]
    (str primary snapshot)))

(defn- render-pin-cite-bullet
  [pin-cite]
  (let [link-part (render-pin-cite-link pin-cite)
        attribution (let [parts (cond-> []
                                  (seq (:authors pin-cite))
                                  (conj (string/join ", " (:authors pin-cite)))
                                  (some? (:year pin-cite))
                                  (conj (str (:year pin-cite))))]
                      (when (seq parts)
                        (str " — " (string/join ", " parts))))
        meta-parts (cond-> [(code-span (:source_id pin-cite))]
                     (:path pin-cite) (conj (code-span (:path pin-cite)))
                     (:locator pin-cite) (conj (:locator pin-cite)))
        header (str "- " link-part attribution " (" (string/join ", " meta-parts) ")")]
    (if-let [q (:quote_context pin-cite)]
      (str header "\n\n  > " q)
      header)))

;; ---------------------------------------------------------------------------
;; Drift diffs, breadcrumbs, rationale, and section index helpers
;; ---------------------------------------------------------------------------

(defn- index-section-titles
  [sections]
  (letfn [(walk [secs acc]
            (reduce (fn [m sec]
                      (let [m1 (if (non-blank? (:title sec))
                                 (assoc m (:id sec) (normalize-inline (:title sec)))
                                 m)]
                        (if (seq (:children sec))
                          (walk (:children sec) m1)
                          m1)))
                    acc
                    secs))]
    (walk (or sections []) {})))

(defn- index-private-sources-and-witnesses
  [pin-cite-cards show-private?]
  (reduce-kv
   (fn [acc _pid card]
     (if (card-redacted? card show-private?)
       (-> acc
           (update :sources conj (:source_id card))
           (update :pin-cites conj (:pin_cite_id card))
           (cond-> (:witness_id card) (update :witnesses conj (:witness_id card))))
       acc))
   {:sources #{} :pin-cites #{} :witnesses #{}}
   pin-cite-cards))

(defn- extract-drift-diffs
  [drift-badge private-idx show-private? excerpt-placeholder]
  (let [cits (vec (or (:citations drift-badge) []))
        relevant-cits (filterv (fn [c]
                                 (or (some? (:diff c))
                                     (contains? drifted-statuses (:status c))))
                               cits)
        entries (if (seq relevant-cits)
                  relevant-cits
                  (when (or (some? (:diff drift-badge))
                            (contains? drifted-statuses (:status drift-badge)))
                    [(assoc drift-badge :source_id nil)]))]
    (mapv (fn [entry]
            (let [redacted? (boolean
                             (or (true? (:redacted entry))
                                 (true? (get-in entry [:diff :redacted]))
                                 (and (not show-private?)
                                      (or (contains? (:sources private-idx) (:source_id entry))
                                          (contains? (:pin-cites private-idx) (:pin_cite_id entry))))))]
              (medley/assoc-some
               {:status (:status entry)
                :failed (boolean (:failed entry))
                :redacted? redacted?}
               :source_id (:source_id entry)
               :citation_id (:citation_id entry)
               :reason (:reason entry)
               :message (when-not redacted? (normalize-inline (:message entry)))
               :diff_text (if redacted?
                            excerpt-placeholder
                            (or (get-in entry [:diff :diff])
                                (when (seq (get-in entry [:diff :lines]))
                                  (string/join "\n" (get-in entry [:diff :lines])))
                                (when (or (some? (get-in entry [:diff :expected]))
                                          (some? (get-in entry [:diff :actual])))
                                  (str "--- pinned\n+++ observed\n-"
                                       (get-in entry [:diff :expected] "")
                                       "\n+"
                                       (get-in entry [:diff :actual] ""))))))))
          (or entries []))))

(defn- extract-claim-summary
  [item]
  (let [title (normalize-inline (:title item))
        raw-summary (or (normalize-inline (:summary item))
                        (when (non-blank? (:body item))
                          (some-> (->> (string/split-lines (:body item))
                                       (map string/trim)
                                       (remove string/blank?)
                                       first)
                                  (string/replace #"^#{1,6}\s+" "")
                                  normalize-inline)))]
    (when (and (non-blank? raw-summary)
               (not= raw-summary title))
      raw-summary)))

(defn- format-section-cell
  [item section-titles]
  (let [path-ids (or (seq (:section_path item))
                     (when (:section_id item) [(:section_id item)]))]
    (if (seq path-ids)
      (string/join " / "
                   (map (fn [sid]
                          (if-let [t (get section-titles sid)]
                            (table-cell t)
                            (table-code-cell sid)))
                        path-ids))
      "—")))

(defn- format-drift-cell
  [drift-badge]
  (let [status-name (name (or (:status drift-badge) :unanchored))
        qualifiers (cond-> []
                     (true? (:failed drift-badge)) (conj "failed")
                     (true? (:outer_churn_suppressed drift-badge)) (conj "outer churn suppressed")
                     (true? (:rewrap_only drift-badge)) (conj "rewrap only"))]
    (if (seq qualifiers)
      (str (table-code-cell status-name) " (" (string/join ", " qualifiers) ")")
      (table-code-cell status-name))))

(defn- format-enforcement-cell
  [enf-badge]
  (let [mode-name (name (or (:mode enf-badge) :prompt_only))
        rule-ids (:rule_ids enf-badge)
        tools (:tools enf-badge)
        stages (:stages enf-badge)
        strength (:highest_strength enf-badge)
        details (cond-> []
                  (seq rule-ids)
                  (conj (string/join ", " (map table-code-cell rule-ids)))
                  (some? strength)
                  (conj (table-code-cell (name strength)))
                  (seq tools)
                  (conj (string/join ", " (map table-code-cell tools)))
                  (seq stages)
                  (conj (string/join ", " (map table-code-cell stages))))]
    (if (seq details)
      (str (table-code-cell mode-name) " (" (string/join "; " details) ")")
      (table-code-cell mode-name))))

(defn- format-origin-cell
  [item]
  (let [orig (table-code-cell (name (:origin item)))
        disp (:disposition item)]
    (if (and (some? disp) (not= :included disp))
      (str orig " (" (table-code-cell (name disp)) ")")
      orig)))

;; ---------------------------------------------------------------------------
;; Progressive disclosure (<details>) renderers
;; ---------------------------------------------------------------------------

(defn- format-warrant-inline
  [warrant]
  (when (map? warrant)
    (let [parts (cond-> [(str "warrant " (code-span (:kind warrant)))]
                  (non-blank? (:verifier warrant))
                  (conj (str "verifier " (code-span (:verifier warrant))))
                  (non-blank? (:artifact_sha256 warrant))
                  (conj (code-span (:artifact_sha256 warrant))))
          head (string/join ", " parts)]
      (if-let [sum (normalize-inline (:summary warrant))]
        (str head ": " sum)
        head))))

(defn- format-rejected-alt-line
  [alt private-witnesses indent]
  (let [opt (normalize-inline (:option alt))
        wids (when (seq (:witness_ids alt))
               (str " ("
                    (string/join ", "
                                 (map (fn [wid]
                                        (if (contains? private-witnesses wid)
                                          (str (code-span wid) " (redacted)")
                                          (code-span wid)))
                                      (sort (:witness_ids alt))))
                    ")"))
        reason-texts (->> (:reasons alt)
                          (keep #(normalize-inline (:text %)))
                          vec)
        reason-suffix (when (seq reason-texts)
                        (str " — " (string/join " " reason-texts)))]
    (str indent "- **Rejected alternative:** " opt wids reason-suffix)))

(defn- render-breadcrumbs-details
  [breadcrumbs private-witnesses]
  (when (seq breadcrumbs)
    (let [n (count breadcrumbs)
          summary-html (str "<b>Derivation chain</b> (<code>" n "</code> "
                            (pluralize n "step" "steps") ")")
          lines (mapcat
                 (fn [bc]
                   (let [badges (cond-> [(code-span (name (:target_kind bc)))]
                                  (:relation bc)
                                  (conj (str "relation " (code-span (name (:relation bc)))))
                                  (:warrant bc)
                                  (conj (format-warrant-inline (:warrant bc)))
                                  (true? (:redacted bc))
                                  (conj "redacted"))
                         head (str "- Step " (:depth bc) ": "
                                   (code-span (:from bc)) " -> " (code-span (:to bc))
                                   " (" (string/join ", " badges) ")")
                         maint-lines (keep (fn [r]
                                             (when-let [t (normalize-inline (:text r))]
                                               (str "  - **Maintainer rationale:** " t)))
                                           (:maintainer_reasons bc))
                         div-lines (keep (fn [note]
                                           (when-let [t (normalize-inline note)]
                                             (str "  - **Divergence note:** " t)))
                                         (:diverge_notes bc))
                         alt-lines (map #(format-rejected-alt-line % private-witnesses "  ")
                                        (:rejected_alternatives bc))]
                     (concat [head] maint-lines div-lines alt-lines)))
                 breadcrumbs)]
      (format-details summary-html (string/join "\n" lines)))))

(defn- render-rationale-details
  [item private-witnesses]
  (let [maint (vec (keep #(normalize-inline (:text %)) (:maintainer_reasons item)))
        divs (vec (keep normalize-inline (:diverge_notes item)))
        alts (vec (:rejected_alternatives item))]
    (when (or (seq maint) (seq divs) (seq alts))
      (let [counts (cond-> []
                     (seq maint) (conj (str "<code>" (count maint) "</code> "
                                            (pluralize (count maint) "maintainer note" "maintainer notes")))
                     (seq divs) (conj (str "<code>" (count divs) "</code> "
                                           (pluralize (count divs) "divergence note" "divergence notes")))
                     (seq alts) (conj (str "<code>" (count alts) "</code> "
                                           (pluralize (count alts) "rejected alternative" "rejected alternatives"))))
            summary-html (str "<b>Rationale and alternatives</b> (" (string/join ", " counts) ")")
            lines (concat
                   (map #(str "- **Maintainer rationale:** " %) maint)
                   (map #(str "- **Divergence note:** " %) divs)
                   (map #(format-rejected-alt-line % private-witnesses "") alts))]
        (format-details summary-html (string/join "\n" lines))))))

(defn- render-drift-diffs-details
  [drift-badge drift-diffs excerpt-placeholder]
  (when (seq drift-diffs)
    (let [status-html (escape-html (name (or (:status drift-badge) :unanchored)))
          n (count drift-diffs)
          summary-html (str "<b>Drift diff</b> (<code>" status-html "</code>"
                            (when (> n 1)
                              (str ", <code>" n "</code> citations"))
                            ")")
          blocks (map (fn [{:keys [source_id citation_id status failed redacted? message diff_text]}]
                        (let [label (or (when source_id (code-span source_id))
                                        (when citation_id (code-span citation_id))
                                        "Citation")
                              meta (cond-> [(code-span (name status))]
                                     failed (conj "failed")
                                     redacted? (conj "redacted"))
                              head (str "- " label " (" (string/join ", " meta) ")"
                                        (when (non-blank? message)
                                          (str " — " message)))]
                          (cond
                            redacted?
                            (str head "\n\n  Unified diff redacted for private or copyrighted witness (" (code-span excerpt-placeholder) ").")

                            (non-blank? diff_text)
                            (str head "\n\n" (fenced-code-block "diff" diff_text))

                            :else head)))
                      drift-diffs)]
      (format-details summary-html (string/join "\n\n" blocks)))))

;; ---------------------------------------------------------------------------
;; Pure IR projection & GFM rendering
;; ---------------------------------------------------------------------------

(defn- normalize-view-model
  [view-model]
  (if (and (map? view-model) (contains? view-model "schema_version"))
    (schema/decode :citena/ViewModel view-model)
    view-model))

(defn build-projection
  "Builds a pure, deterministic intermediate representation (IR) for
  `CITATIONS.md` strictly from `:citena/ViewModel` map `view-model`.

  Options:
  - `:show-private` — preserve unredacted private witness links, paths, and
    excerpts when `true` (default `false`).
  - `:title` — optional H1 title override."
  ([view-model]
   (build-projection view-model {}))
  ([view-model {:keys [show-private title]
                :or {show-private false}}]
   (let [vm (normalize-view-model view-model)
         show-private? (true? show-private)
         {:keys [path-placeholder excerpt-placeholder]} (privacy-placeholders)
         cards (or (:pin_cite_cards vm) {})
         section-titles (index-section-titles (:sections vm))
         private-idx (index-private-sources-and-witnesses cards show-private?)
         doc-title (normalize-heading (get-in vm [:document :title]))
         heading-title (or (normalize-heading title)
                           (if doc-title
                             (str "Citations — " doc-title)
                             "Citations"))
         doc-desc (normalize-inline (get-in vm [:document :description]))
         card-opts {:show-private? show-private?
                    :path-placeholder path-placeholder
                    :excerpt-placeholder excerpt-placeholder}
         projected-items
         (mapv (fn [item]
                 (let [raw-title (normalize-heading (:title item))
                       item-heading (if (and raw-title (not= raw-title (:id item)))
                                      (str raw-title " (" (code-span (:id item)) ")")
                                      (code-span (:id item)))
                       pin-cites (mapv (fn [pid]
                                         (project-pin-cite-card pid (get cards pid {:pin_cite_id pid :source_id pid}) card-opts))
                                       (or (:pin_cite_ids item) []))
                       drift-diffs (extract-drift-diffs (:drift_badge item) private-idx show-private? excerpt-placeholder)]
                   (medley/assoc-some
                    {:id (:id item)
                     :heading item-heading
                     :origin (:origin item)
                     :disposition (or (:disposition item) :included)
                     :section_cell (format-section-cell item section-titles)
                     :drift_badge (:drift_badge item)
                     :enforcement_badge (:enforcement_badge item)
                     :pin_cites pin-cites
                     :breadcrumbs (vec (or (:reasoning_breadcrumbs item) []))
                     :maintainer_reasons (vec (or (:maintainer_reasons item) []))
                     :diverge_notes (vec (or (:diverge_notes item) []))
                     :rejected_alternatives (vec (or (:rejected_alternatives item) []))
                     :drift_diffs drift-diffs}
                    :title raw-title
                    :verification_status (:verification_status item)
                    :summary (extract-claim-summary item))))
               (or (:items vm) []))
         by-origin (group-by :origin projected-items)
         sections (into []
                        (keep (fn [{:keys [origin heading anchor]}]
                                (let [items (vec (get by-origin origin []))]
                                  (when (seq items)
                                    {:origin origin
                                     :heading heading
                                     :anchor anchor
                                     :items items}))))
                        origin-specs)
         scrub-targets (collect-private-scrub-targets cards show-private?)]
     (medley/assoc-some
      {:title heading-title
       :summary (:summary vm)
       :sections sections
       :ledgers (vec (or (:ledgers vm) []))
       :private-witnesses (:witnesses private-idx)
       :scrub-targets scrub-targets
       :path-placeholder path-placeholder
       :excerpt-placeholder excerpt-placeholder
       :show-private? show-private?}
      :description doc-desc))))

(defn- render-summary-table
  [summary non-empty-origins]
  (let [origin-counts (or (:origin summary) {})
        drift-counts (or (:drift summary) {})
        enf-counts (or (:enforcement summary) {})
        total (or (:total summary) 0)
        origin-rows (map (fn [{:keys [origin heading anchor]}]
                           (let [cnt (get origin-counts origin 0)
                                 label (if (contains? non-empty-origins origin)
                                         (str "[" heading "](#" anchor ") (" (table-code-cell (name origin)) ")")
                                         (str heading " (" (table-code-cell (name origin)) ")"))]
                             (str "| Origin | " label " | " cnt " |")))
                         origin-specs)
        drift-rows (map (fn [{:keys [status label]}]
                          (let [cnt (get drift-counts status 0)]
                            (str "| Drift | " label " (" (table-code-cell (name status)) ") | " cnt " |")))
                        drift-specs)
        enf-rows (map (fn [{:keys [mode label]}]
                        (let [cnt (get enf-counts mode 0)]
                          (str "| Enforcement (`norma`) | " label " (" (table-code-cell (name mode)) ") | " cnt " |")))
                      enforcement-specs)
        total-row (str "| Total | All items | " total " |")]
    (str "## Summary\n\n"
         "| Category | Bucket | Count |\n"
         "| --- | --- | ---: |\n"
         (string/join "\n" (concat origin-rows drift-rows enf-rows [total-row])))))

(defn- render-item
  [item {:keys [private-witnesses excerpt-placeholder]}]
  (let [meta-table (str "| Origin | Drift | Enforcement | Section | Verification |\n"
                        "| --- | --- | --- | --- | --- |\n"
                        "| " (format-origin-cell item)
                        " | " (format-drift-cell (:drift_badge item))
                        " | " (format-enforcement-cell (:enforcement_badge item))
                        " | " (:section_cell item)
                        " | " (table-code-cell (some-> (:verification_status item) name)) " |")
        pin-cite-block (when (seq (:pin_cites item))
                         (string/join "\n\n" (map render-pin-cite-bullet (:pin_cites item))))
        bc-details (render-breadcrumbs-details (:breadcrumbs item) private-witnesses)
        rat-details (render-rationale-details item private-witnesses)
        diff-details (render-drift-diffs-details (:drift_badge item) (:drift_diffs item) excerpt-placeholder)
        blocks (remove nil?
                       [(str "### " (:heading item))
                        meta-table
                        (:summary item)
                        pin-cite-block
                        bc-details
                        rat-details
                        diff-details])]
    (string/join "\n\n" blocks)))

(defn- render-origin-section
  [{:keys [heading items]} render-ctx]
  (str "## " heading "\n\n"
       (string/join "\n\n" (map #(render-item % render-ctx) items))))

(defn- render-ledgers-section
  [ledgers]
  (when (seq ledgers)
    (let [rows (map (fn [{:keys [ledger_id as_of summary]}]
                      (str "| " (table-code-cell ledger_id)
                           " | " (table-cell as_of)
                           " | " (get summary :total 0)
                           " | " (get summary :confirmed 0)
                           " | " (get summary :changed 0)
                           " | " (get summary :inconclusive 0)
                           " | " (get summary :expired 0) " |"))
                    ledgers)]
      (str "## Observation ledgers\n\n"
           "| Ledger | As of | Total | Confirmed | Changed | Inconclusive | Expired |\n"
           "| --- | --- | ---: | ---: | ---: | ---: | ---: |\n"
           (string/join "\n" rows)))))

(defn render-projection
  "Renders a structured projection IR map (from `build-projection`) into
  deterministic GitHub Flavored Markdown ending with a single trailing newline."
  [projection]
  (let [{:keys [title description summary sections ledgers
                scrub-targets path-placeholder show-private?]} projection
        non-empty-origins (into #{} (map :origin) sections)
        blocks (remove nil?
                       (concat [(str "# " title)
                                description
                                (render-summary-table summary non-empty-origins)]
                               (map #(render-origin-section % projection) sections)
                               [(render-ledgers-section ledgers)]))
        md (str (string/join "\n\n" blocks) "\n")]
    (if show-private?
      md
      (privacy/scrub-string md scrub-targets path-placeholder))))

(defn render
  "Renders a `:citena/ViewModel` map into deterministic GitHub Flavored
  Markdown (`CITATIONS.md` / `EVIDENCE.md`) formatted to one sentence per line.

  Preserves all `citena.privacy` redactions unless `:show-private true`."
  ([view-model]
   (render view-model {}))
  ([view-model opts]
   (render-projection (build-projection view-model opts))))

(defn render-result
  "Validates `view-model` against `:citena/ViewModel` (decoding JSON-style
  string keys when present) and renders deterministic GitHub Flavored Markdown
  inside a `citena.result` envelope."
  ([view-model]
   (render-result view-model {}))
  ([view-model opts]
   (if-not (map? view-model)
     (result/err :emit/invalid-view-model "View model must be a map")
     (let [normalized (normalize-view-model view-model)
           val-res (schema/validate :citena/ViewModel normalized)]
       (if (result/err? val-res)
         val-res
         (result/ok (render (:value val-res) opts)))))))
