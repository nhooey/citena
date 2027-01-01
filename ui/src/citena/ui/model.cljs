(ns citena.ui.model
  "Pure immutable view-model hydration, combinational filtering, live facet and
  section count aggregation, URL hash/query serialization, and progressive
  windowing for large catalogs (`1,500+` citations). Zero React or DOM
  dependencies."
  (:require
   [clojure.string :as str]))

(def default-page-size
  "Initial number of items rendered per progressive window."
  50)

(def origin-specs
  "Ordered descriptor table for `:citena/Origin` filter pills."
  [{:id "cited"
    :label "Cited"
    :description "Claims grounded in external cited witnesses"}
   {:id "original"
    :label "Personal preference"
    :description "Intentional first-party preferences"}
   {:id "uncited"
    :label "Uncited"
    :description "Rules without cited witnesses or personal-preference origin"}])

(def enforcement-specs
  "Ordered descriptor table for `norma` enforcement mode filter pills."
  [{:id "blocking"
    :label "Blocking"
    :group :enforced
    :description "Verified fail-closed norma enforcement"}
   {:id "advisory"
    :label "Advisory"
    :group :enforced
    :description "Advisory or unverified norma enforcement"}
   {:id "prompt_only"
    :label "Prompt-only"
    :group :prompt-only
    :description "No automated norma rule attached"}])

(def drift-specs
  "Ordered descriptor table for 4-state drift status plus unanchored."
  [{:id "quote_drift"
    :label "Quote drift"
    :severity 0}
   {:id "context_drift"
    :label "Context drift"
    :severity 1}
   {:id "unanchored"
    :label "Unanchored"
    :severity 2}
   {:id "ambient_update"
    :label "Ambient update"
    :severity 3}
   {:id "fresh"
    :label "Fresh"
    :severity 4}])

(def valid-origins
  (into #{} (map :id) origin-specs))

(def valid-enforcements
  (into #{} (map :id) enforcement-specs))

(def enforced-modes
  (into #{} (comp (filter #(= :enforced (:group %))) (map :id)) enforcement-specs))

(def valid-drifts
  (into #{} (map :id) drift-specs))

(def valid-diff-modes
  #{"unified" "side-by-side"})

(def origin-label-by-id
  (into {} (map (juxt :id :label)) origin-specs))

(def enforcement-label-by-id
  (into {} (map (juxt :id :label)) enforcement-specs))

(def drift-label-by-id
  (into {} (map (juxt :id :label)) drift-specs))

(def default-filter-state
  "Canonical default viewer filter and disclosure state."
  {:origins #{}
   :enforcements #{}
   :drifts #{}
   :query ""
   :section nil
   :diff-mode "unified"
   :expanded #{}
   :visible-limit default-page-size})

;; ---------------------------------------------------------------------------
;; Small pure helpers
;; ---------------------------------------------------------------------------

(defn ->str
  "Converts keywords or strings to plain strings; returns nil for nil."
  [v]
  (cond
    (nil? v) nil
    (string? v) v
    (keyword? v) (if-let [ns-part (namespace v)]
                   (str ns-part "/" (name v))
                   (name v))
    :else (str v)))

(defn non-blank?
  "Returns true when `s` is a non-blank string."
  [s]
  (and (string? s) (not (str/blank? s))))

(defn safe-http-url
  "Returns `u` when it is an http(s) URL string, otherwise nil."
  [u]
  (when (non-blank? u)
    (let [trimmed (str/trim u)
          lower (str/lower-case trimmed)]
      (when (or (str/starts-with? lower "https://")
                (str/starts-with? lower "http://"))
        trimmed))))

(defn short-sha256
  "Formats a `sha256:<hex>` digest to a compact 12-hex-char label."
  [digest]
  (when (non-blank? digest)
    (let [raw (if (str/starts-with? digest "sha256:")
                (subs digest 7)
                digest)]
      (if (> (count raw) 12)
        (subs raw 0 12)
        raw))))

(defn parse-unified-diff-lines
  "Returns a vector of `{:kind kw :text s}` records for a `DriftDiff` map."
  [diff-map]
  (let [raw-lines (cond
                    (seq (:lines diff-map)) (:lines diff-map)
                    (non-blank? (:diff diff-map)) (str/split-lines (:diff diff-map))
                    :else [])]
    (mapv (fn [line]
            (let [s (str line)
                  kind (cond
                         (or (str/starts-with? s "--- ")
                             (str/starts-with? s "+++ ")) :header
                         (str/starts-with? s "@@") :hunk
                         (str/starts-with? s "+") :add
                         (str/starts-with? s "-") :del
                         :else :context)]
              {:kind kind :text s}))
          raw-lines)))

;; ---------------------------------------------------------------------------
;; Hydration & normalization
;; ---------------------------------------------------------------------------

(defn- normalize-drift-badge
  [badge]
  (if (map? badge)
    (-> badge
        (update :status #(or (->str %) "unanchored"))
        (update :reason ->str)
        (update :citations
                (fn [cits]
                  (when (sequential? cits)
                    (mapv (fn [c]
                            (-> c
                                (update :status #(or (->str %) "unanchored"))
                                (update :reason ->str)))
                          cits)))))
    {:status "unanchored"
     :failed false}))

(defn- normalize-enforcement-badge
  [badge]
  (if (map? badge)
    (-> badge
        (update :mode #(or (->str %) "prompt_only"))
        (update :highest_strength ->str)
        (update :wiring_status ->str)
        (update :fail_policy ->str)
        (update :rule_ids #(vec (or % [])))
        (update :stages #(vec (or % [])))
        (update :tools #(vec (or % [])))
        (update :buckets #(when (seq %) (vec %))))
    {:mode "prompt_only"
     :rule_ids []
     :stages []
     :tools []}))

(defn- normalize-breadcrumb
  [bc]
  (-> bc
      (update :target_kind ->str)
      (update :relation ->str)
      (update :reasons #(vec (or % [])))
      (update :maintainer_reasons #(vec (or % [])))
      (update :agent_reasons #(vec (or % [])))
      (update :diverge_notes #(vec (or % [])))
      (update :rejected_alternatives #(vec (or % [])))))

(defn- normalize-item
  [item]
  (-> item
      (update :id ->str)
      (update :kind ->str)
      (update :disposition #(or (->str %) "included"))
      (update :verification_status ->str)
      (update :origin #(or (->str %) "uncited"))
      (update :ground_witness_ids #(vec (or % [])))
      (update :ground_source_ids #(vec (or % [])))
      (update :ground_work_ids #(vec (or % [])))
      (update :pin_cite_ids #(vec (or % [])))
      (update :reasoning_breadcrumbs #(mapv normalize-breadcrumb (or % [])))
      (update :maintainer_reasons #(vec (or % [])))
      (update :agent_reasons #(vec (or % [])))
      (update :diverge_notes #(vec (or % [])))
      (update :rejected_alternatives #(vec (or % [])))
      (update :drift_badge normalize-drift-badge)
      (update :enforcement_badge normalize-enforcement-badge)))

(defn- normalize-card
  [pid card]
  (-> card
      (assoc :pin_cite_id (or (->str (:pin_cite_id card)) (->str pid)))
      (update :source_id ->str)
      (update :kind ->str)
      (update :visibility ->str)
      (update-in [:container :kind] ->str)
      (update-in [:span :match_mode] ->str)))

(defn- normalize-cards-map
  [raw-cards]
  (if-not (map? raw-cards)
    {}
    (reduce-kv (fn [acc k v]
                 (let [pid (->str k)]
                   (assoc acc pid (normalize-card pid (if (map? v) v {})))))
               {}
               raw-cards)))

(defn- normalize-section
  [sec]
  (-> sec
      (update :id ->str)
      (update :item_ids #(vec (or % [])))
      (update :children #(mapv normalize-section (or % [])))))

(defn normalize-view-model
  "Normalizes a ClojureScript view-model map (parsed from JSON or constructed
  in tests) so enum fields are plain strings and `:pin_cite_cards` preserves
  exact string keys even when pin-cite IDs contain `/` or `#`."
  [raw]
  (cond
    (not (map? raw))
    {:error {:code :view-model/invalid-shape
             :message "View model payload must be a JSON object."}}

    (not= 1 (:schema_version raw))
    {:error {:code :view-model/unsupported-schema-version
             :message (str "Unsupported view model schema_version: "
                           (pr-str (:schema_version raw)))}}

    (not (sequential? (:items raw)))
    {:error {:code :view-model/missing-items
             :message "View model payload is missing an items array."}}

    :else
    {:ok {:schema_version 1
          :document (:document raw)
          :summary (:summary raw)
          :sections (mapv normalize-section (or (:sections raw) []))
          :items (mapv normalize-item (:items raw))
          :pin_cite_cards (normalize-cards-map (:pin_cite_cards raw))
          :ledgers (vec (or (:ledgers raw) []))}}))

(defn- js-object->pin-cite-cards
  "Converts a raw JS `pin_cite_cards` object into a ClojureScript map whose
  outer keys remain exact strings while card fields are keywordized."
  [js-cards]
  (if (and (some? js-cards) (= "object" (goog/typeOf js-cards)))
    (reduce (fn [acc k]
              (let [raw-card (aget js-cards k)
                    clj-card (js->clj raw-card :keywordize-keys true)]
                (assoc acc k (normalize-card k (if (map? clj-card) clj-card {})))))
            {}
            (js/Object.keys js-cards))
    {}))

(defn parse-view-model-json
  "Parses raw JSON text (including `</script>`-escaped `<\\/` payloads from
  inline `--single-file` `<script id=\"citena-view-model\">` elements) into a
  normalized `{:ok view-model}` or `{:error {:code ... :message ...}}` result."
  [json-text]
  (if-not (non-blank? json-text)
    {:error {:code :view-model/empty-json
             :message "View model JSON payload is empty."}}
    (try
      (let [parsed (js/JSON.parse json-text)]
        (if-not (and (some? parsed) (= "object" (goog/typeOf parsed)))
          {:error {:code :view-model/invalid-shape
                   :message "View model JSON root must be an object."}}
          (let [clj-vm (js->clj parsed :keywordize-keys true)
                cards (js-object->pin-cite-cards (aget parsed "pin_cite_cards"))]
            (normalize-view-model (assoc clj-vm :pin_cite_cards cards)))))
      (catch :default e
        {:error {:code :view-model/json-parse-error
                 :message (str "Failed to parse view-model JSON: "
                               (or (.-message e) (str e)))}}))))

;; ---------------------------------------------------------------------------
;; Pure filter state transitions
;; ---------------------------------------------------------------------------

(defn- toggle-set-member
  [s v]
  (if (contains? s v)
    (disj s v)
    (conj s v)))

(defn toggle-origin
  [state origin-id]
  (if (contains? valid-origins origin-id)
    (-> state
        (update :origins toggle-set-member origin-id)
        (assoc :visible-limit default-page-size))
    state))

(defn isolate-origin
  [state origin-id]
  (if (contains? valid-origins origin-id)
    (-> state
        (assoc :origins (if (= #{origin-id} (:origins state)) #{} #{origin-id}))
        (assoc :visible-limit default-page-size))
    state))

(defn clear-origins
  [state]
  (-> state
      (assoc :origins #{})
      (assoc :visible-limit default-page-size)))

(defn toggle-enforcement
  [state mode-id]
  (if (contains? valid-enforcements mode-id)
    (-> state
        (update :enforcements toggle-set-member mode-id)
        (assoc :visible-limit default-page-size))
    state))

(defn toggle-enforced-group
  "Toggles the combined `norma`-enforced group (`blocking` + `advisory`)."
  [state]
  (-> state
      (assoc :enforcements (if (= enforced-modes (:enforcements state))
                             #{}
                             enforced-modes))
      (assoc :visible-limit default-page-size)))

(defn isolate-enforcement
  [state mode-id]
  (if (contains? valid-enforcements mode-id)
    (-> state
        (assoc :enforcements (if (= #{mode-id} (:enforcements state)) #{} #{mode-id}))
        (assoc :visible-limit default-page-size))
    state))

(defn clear-enforcements
  [state]
  (-> state
      (assoc :enforcements #{})
      (assoc :visible-limit default-page-size)))

(defn toggle-drift
  [state drift-id]
  (if (contains? valid-drifts drift-id)
    (-> state
        (update :drifts toggle-set-member drift-id)
        (assoc :visible-limit default-page-size))
    state))

(defn isolate-drift
  [state drift-id]
  (if (contains? valid-drifts drift-id)
    (-> state
        (assoc :drifts (if (= #{drift-id} (:drifts state)) #{} #{drift-id}))
        (assoc :visible-limit default-page-size))
    state))

(defn clear-drifts
  [state]
  (-> state
      (assoc :drifts #{})
      (assoc :visible-limit default-page-size)))

(defn set-query
  [state q]
  (-> state
      (assoc :query (str (or q "")))
      (assoc :visible-limit default-page-size)))

(defn set-section
  [state section-id]
  (-> state
      (assoc :section (when (non-blank? section-id)
                        (if (= section-id (:section state)) nil section-id)))
      (assoc :visible-limit default-page-size)))

(defn set-diff-mode
  [state mode]
  (if (contains? valid-diff-modes mode)
    (assoc state :diff-mode mode)
    state))

(defn toggle-expanded
  [state item-id]
  (if (non-blank? item-id)
    (update state :expanded toggle-set-member item-id)
    state))

(defn show-more
  [state]
  (update state :visible-limit (fnil + default-page-size) default-page-size))

(defn show-all
  [state total]
  (assoc state :visible-limit (max default-page-size (or total 0))))

(defn reset-filters
  [state]
  (-> default-filter-state
      (assoc :diff-mode (or (:diff-mode state) "unified"))
      (assoc :expanded (or (:expanded state) #{}))))

(defn active-filter-count
  [state]
  (+ (if (seq (:origins state)) 1 0)
     (if (seq (:enforcements state)) 1 0)
     (if (seq (:drifts state)) 1 0)
     (if (non-blank? (:query state)) 1 0)
     (if (non-blank? (:section state)) 1 0)))

;; ---------------------------------------------------------------------------
;; Combinational filtering, live facet counts, section counts, & windowing
;; ---------------------------------------------------------------------------

(defn item-matches-origin?
  [origins item]
  (or (empty? origins)
      (contains? origins (:origin item))))

(defn item-matches-enforcement?
  [enforcements item]
  (or (empty? enforcements)
      (contains? enforcements (get-in item [:enforcement_badge :mode] "prompt_only"))))

(defn item-matches-drift?
  [drifts item]
  (or (empty? drifts)
      (contains? drifts (get-in item [:drift_badge :status] "unanchored"))))

(defn item-matches-section?
  [section-id item]
  (or (nil? section-id)
      (= section-id (:section_id item))
      (boolean (some #(= section-id %) (:section_path item)))))

(defn- item-searchable-text
  [item pin-cite-cards]
  (let [cards (keep #(get pin-cite-cards %) (:pin_cite_ids item))
        parts (concat [(:id item)
                       (:title item)
                       (:summary item)
                       (:body item)
                       (:section_id item)
                       (:origin item)
                       (get-in item [:drift_badge :status])
                       (get-in item [:drift_badge :message])
                       (get-in item [:enforcement_badge :mode])]
                      (get-in item [:enforcement_badge :rule_ids])
                      (get-in item [:enforcement_badge :stages])
                      (get-in item [:enforcement_badge :tools])
                      (:pin_cite_ids item)
                      (:diverge_notes item)
                      (map :text (:maintainer_reasons item))
                      (map :text (:agent_reasons item))
                      (map :option (:rejected_alternatives item))
                      (mapcat (fn [bc]
                                [(:to bc) (:relation bc) (get-in bc [:warrant :summary])])
                              (:reasoning_breadcrumbs item))
                      (mapcat (fn [card]
                                [(:title card)
                                 (:source_id card)
                                 (:witness_id card)
                                 (:excerpt card)
                                 (:url card)
                                 (get-in card [:container :value])
                                 (str/join " " (:authors card))])
                              cards))]
    (->> parts
         (filter non-blank?)
         (str/join " ")
         str/lower-case)))

(defn item-matches-query?
  [query-tokens item pin-cite-cards]
  (if (empty? query-tokens)
    true
    (let [haystack (item-searchable-text item pin-cite-cards)]
      (every? #(str/includes? haystack %) query-tokens))))

(defn tokenize-query
  [q]
  (if (non-blank? q)
    (->> (str/split (str/lower-case (str/trim q)) #"\s+")
         (remove str/blank?)
         vec)
    []))

(defn filter-items
  "Filters `(:items view-model)` combinatorially across origin, enforcement,
  drift, section, and search query, preserving deterministic document order."
  [view-model state]
  (let [items (or (:items view-model) [])
        cards (or (:pin_cite_cards view-model) {})
        origins (or (:origins state) #{})
        enforcements (or (:enforcements state) #{})
        drifts (or (:drifts state) #{})
        section (:section state)
        tokens (tokenize-query (:query state))]
    (into []
          (filter (fn [item]
                    (and (item-matches-origin? origins item)
                         (item-matches-enforcement? enforcements item)
                         (item-matches-drift? drifts item)
                         (item-matches-section? section item)
                         (item-matches-query? tokens item cards))))
          items)))

(defn- count-by-key
  [ids items key-fn]
  (let [freqs (frequencies (map key-fn items))]
    (into {} (map (fn [id] [id (get freqs id 0)])) ids)))

(defn facet-counts
  "Computes live facet counts for each filter group with cross-filtering: each
  facet reflects all *other* active filters so pills never hide sibling counts."
  [view-model state]
  (let [items (or (:items view-model) [])
        cards (or (:pin_cite_cards view-model) {})
        origins (or (:origins state) #{})
        enforcements (or (:enforcements state) #{})
        drifts (or (:drifts state) #{})
        section (:section state)
        tokens (tokenize-query (:query state))
        base-items (into []
                         (filter (fn [item]
                                   (and (item-matches-section? section item)
                                        (item-matches-query? tokens item cards))))
                         items)
        for-origin (filter (fn [item]
                             (and (item-matches-enforcement? enforcements item)
                                  (item-matches-drift? drifts item)))
                           base-items)
        for-enf (filter (fn [item]
                          (and (item-matches-origin? origins item)
                               (item-matches-drift? drifts item)))
                        base-items)
        for-drift (filter (fn [item]
                            (and (item-matches-origin? origins item)
                                 (item-matches-enforcement? enforcements item)))
                          base-items)
        enf-counts (count-by-key (map :id enforcement-specs)
                                 for-enf
                                 #(get-in % [:enforcement_badge :mode] "prompt_only"))]
    {:origin (count-by-key (map :id origin-specs) for-origin :origin)
     :enforcement enf-counts
     :enforced_total (+ (get enf-counts "blocking" 0)
                        (get enf-counts "advisory" 0))
     :drift (count-by-key (map :id drift-specs)
                          for-drift
                          #(get-in % [:drift_badge :status] "unanchored"))}))

(defn section-tree-with-counts
  "Annotates every section in `(:sections view-model)` with `:matching_count`,
  `:total_count`, and `:matching_direct_ids` derived from `filtered-items`."
  [view-model filtered-items]
  (let [matching-set (into #{} (map :id) filtered-items)]
    (letfn [(annotate [sec]
              (let [children (mapv annotate (or (:children sec) []))
                    direct-ids (vec (or (:item_ids sec) []))
                    matching-direct (filterv #(contains? matching-set %) direct-ids)
                    child-match (reduce + 0 (map :matching_count children))
                    child-total (reduce + 0 (map :total_count children))
                    total-count (or (get-in sec [:summary :total])
                                    (+ (count direct-ids) child-total))]
                (assoc sec
                       :children children
                       :matching_direct_ids matching-direct
                       :matching_count (+ (count matching-direct) child-match)
                       :total_count total-count)))]
      (mapv annotate (or (:sections view-model) [])))))

(defn visible-items-window
  "Returns a bounded progressive slice of `filtered-items` so `1,500+`-citation
  catalogs render instantaneously while preserving full counts."
  [filtered-items state]
  (let [total (count filtered-items)
        limit (max 1 (or (:visible-limit state) default-page-size))
        shown (min total limit)
        sliced (if (< shown total)
                 (subvec filtered-items 0 shown)
                 filtered-items)]
    {:items sliced
     :shown-count shown
     :total-count total
     :remaining (- total shown)
     :truncated? (< shown total)}))

(defn project-view
  "Single pure projection from `[view-model state]` to all view data needed by
  UIx components."
  [view-model state]
  (let [all-items (or (:items view-model) [])
        total-items (count all-items)
        filtered (filter-items view-model state)
        filtered-count (count filtered)]
    {:total-items total-items
     :filtered-items filtered
     :filtered-count filtered-count
     :window (visible-items-window filtered state)
     :facet-counts (facet-counts view-model state)
     :sections (section-tree-with-counts view-model filtered)
     :active-filters (active-filter-count state)
     :empty-catalog? (zero? total-items)
     :zero-matches? (and (pos? total-items) (zero? filtered-count))}))

;; ---------------------------------------------------------------------------
;; URL hash/query state serialization & round-tripping
;; ---------------------------------------------------------------------------

(defn- encode-param
  [k v]
  (str (js/encodeURIComponent k) "=" (js/encodeURIComponent v)))

(defn- safe-decode
  [s]
  (try
    (js/decodeURIComponent (str/replace (or s "") "+" " "))
    (catch :default _
      (or s ""))))

(defn filter-state->query-string
  "Serializes non-default filter and disclosure state to a canonical URL query
  string (without leading `?` or `#`). Returns `\"\"` when at default state."
  [state]
  (let [origins (sort (filter valid-origins (:origins state)))
        enfs (sort (filter valid-enforcements (:enforcements state)))
        drifts (sort (filter valid-drifts (:drifts state)))
        query (str/trim (or (:query state) ""))
        section (:section state)
        diff-mode (:diff-mode state)
        expanded (sort (filter non-blank? (:expanded state)))
        pairs (cond-> []
                (seq origins) (conj ["origin" (str/join "," origins)])
                (seq enfs) (conj ["enforcement" (str/join "," enfs)])
                (seq drifts) (conj ["drift" (str/join "," drifts)])
                (non-blank? query) (conj ["q" query])
                (non-blank? section) (conj ["section" section])
                (and (contains? valid-diff-modes diff-mode)
                     (not= "unified" diff-mode))
                (conj ["diff" diff-mode])
                (seq expanded) (conj ["expanded" (str/join "," expanded)]))]
    (str/join "&" (map (fn [[k v]] (encode-param k v)) pairs))))

(defn- parse-csv-set
  [raw allowed]
  (if-not (non-blank? raw)
    #{}
    (let [tokens (remove str/blank? (str/split raw #","))]
      (if allowed
        (into #{} (filter allowed) tokens)
        (set tokens)))))

(defn query-string->filter-state
  "Parses a URL hash or query string (`\"?origin=cited\"`, `\"#origin=cited\"`,
  `\"#?origin=cited\"`, or bare `\"origin=cited\"`) into a canonical filter
  state map, safely ignoring unknown or malformed parameters."
  [raw]
  (let [stripped (-> (or raw "")
                     str/trim
                     (str/replace #"^[#?]+" ""))]
    (if (str/blank? stripped)
      default-filter-state
      (reduce
       (fn [acc pair]
         (let [idx (str/index-of pair "=")
               [k v] (if (some? idx)
                       [(safe-decode (subs pair 0 idx))
                        (safe-decode (subs pair (inc idx)))]
                       [(safe-decode pair) ""])]
           (case k
             "origin" (assoc acc :origins (parse-csv-set v valid-origins))
             "enforcement" (assoc acc :enforcements (parse-csv-set v valid-enforcements))
             "drift" (assoc acc :drifts (parse-csv-set v valid-drifts))
             "q" (assoc acc :query v)
             "section" (assoc acc :section (when (non-blank? v) v))
             "diff" (if (contains? valid-diff-modes v)
                      (assoc acc :diff-mode v)
                      acc)
             "expanded" (assoc acc :expanded (parse-csv-set v nil))
             acc)))
       default-filter-state
       (remove str/blank? (str/split stripped #"&"))))))
