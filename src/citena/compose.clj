(ns citena.compose
  "Pure deterministic tree assembly, disposition pruning, `:leaf-handlers`
  Markdown projection, AST-safe `{{ref:id}}` quote interpolation, ATX/Setext
  heading rebasing, and recursive empty-section collapsing."
  (:require
   [citena.ir :as ir]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.rationale :as rationale]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)))

(def ^:private non-included-dispositions
  #{:omitted :rejected :superseded})

(def ^:private trailing-punct-bytes
  #{(byte \.) (byte \,) (byte \;) (byte \:) (byte \!) (byte \?) (byte \)) (byte \])})

(defn- strip-atx-markers
  [^String raw]
  (-> raw
      (string/replace #"^ {0,3}#{1,6}[ \t]*" "")
      (string/replace #"[ \t]+#+[ \t]*$" "")))

(defn- setext-content-text
  [^String raw]
  (let [lines (string/split raw #"\r?\n" -1)]
    (->> (butlast lines)
         (map string/trim)
         (remove empty?)
         (string/join " "))))

(defn- format-atx
  [level ^String text]
  (let [hashes (apply str (repeat level \#))]
    (if (string/blank? text)
      hashes
      (str hashes " " text))))

(defn- format-setext
  [^String raw new-level]
  (let [lines (string/split raw #"\r?\n" -1)
        content-lines (butlast lines)
        underline-char (if (== new-level 1) "=" "-")
        underline-len (max 3 (apply max 0 (map count content-lines)))
        underline (apply str (repeat underline-len underline-char))]
    (string/join "\n" (concat content-lines [underline]))))

(defn- heading-edit
  [^bytes raw-bytes {:keys [level style byte-start byte-end]} target-level normalize-atx?]
  (let [raw (String. (markdown/slice-bytes raw-bytes byte-start byte-end)
                     StandardCharsets/UTF_8)
        replacement (cond
                      (and (= style :setext) (<= target-level 2) (not normalize-atx?))
                      (if (== target-level level)
                        raw
                        (format-setext raw target-level))

                      (= style :setext)
                      (format-atx target-level (setext-content-text raw))

                      :else
                      (format-atx target-level (strip-atx-markers raw)))]
    {:byte-start byte-start
     :byte-end byte-end
     :replacement replacement}))

(defn rebase-headings
  "Rebases all top-level Markdown heading levels in `md` by `delta` using
  `citena.markdown.commonmark/extract-headings` AST byte spans (never regex
  substitution), leaving `#` lines inside fenced code blocks completely
  untouched.

  Options:
  - `:parsers` — format-indexed `citena.parser/ContentParser` map (uses
    `:markdown` when it is a `CommonMarkAdapter`, otherwise `(commonmark/parser)`).
  - `:overflow` — `:clamp` (default, clamps to H1..H6) or `:error` (returns
    `:compose/heading-level-overflow` when any target level falls outside 1..6).
  - `:normalize-atx?` — when true, converts Setext headings to ATX even at
    H1/H2 (default `false`; Setext headings shifted past H2 always convert to
    ATX)."
  ([md delta]
   (rebase-headings md delta {}))
  ([md delta {:keys [parsers overflow normalize-atx?]
              :or {overflow :clamp
                   normalize-atx? false}}]
   (let [md-adapter (let [p (get parsers :markdown)]
                      (if (instance? citena.markdown.commonmark.CommonMarkAdapter p)
                        p
                        (commonmark/parser)))]
     (cond
       (not (string? md))
       (result/err :compose/invalid-markdown "Markdown content must be a string")

       (not (#{:clamp :error} overflow))
       (result/err :compose/invalid-overflow-mode
                   "heading :overflow mode must be :clamp or :error")

       :else
       (result/let-ok [^bytes raw-bytes (utf8/->utf8-bytes md)
                       headings (commonmark/extract-headings md-adapter raw-bytes)]
         (if (empty? headings)
           (result/ok md)
           (let [checked (mapv (fn [h]
                                 (let [raw-lvl (+ (long (:level h)) (long delta))
                                       clamped (max 1 (min 6 raw-lvl))]
                                   {:heading h
                                    :raw-level raw-lvl
                                    :target-level clamped}))
                               headings)
                 overflow-errs (when (= :error overflow)
                                 (into []
                                       (keep (fn [{:keys [heading raw-level]}]
                                               (when (or (< raw-level 1) (> raw-level 6))
                                                 (result/error :compose/heading-level-overflow
                                                               (str "Heading \"" (:text heading)
                                                                    "\" rebased to invalid level " raw-level)
                                                               []))))
                                       checked))]
             (if (seq overflow-errs)
               (result/errors overflow-errs)
               (let [edits (mapv (fn [{:keys [heading target-level]}]
                                   (heading-edit raw-bytes heading target-level normalize-atx?))
                                 checked)
                     updated (markdown/replace-byte-ranges raw-bytes edits)]
                 (result/ok (String. updated StandardCharsets/UTF_8)))))))))))

(defn- rebase-to-target-level
  [md target-level opts]
  (if (or (nil? md) (string/blank? md))
    (result/ok "")
    (let [p (get-in opts [:parsers :markdown])
          md-adapter (if (instance? citena.markdown.commonmark.CommonMarkAdapter p)
                       p
                       (commonmark/parser))]
      (result/bind
       (commonmark/extract-headings md-adapter md)
       (fn [headings]
         (if (empty? headings)
           (result/ok md)
           (let [min-lvl (apply min (map :level headings))
                 delta (max 0 (- (long target-level) (long min-lvl)))
                 has-setext? (boolean (some #(= :setext (:style %)) headings))]
             (if (and (zero? delta) (not (and (:normalize-atx? opts) has-setext?)))
               (result/ok md)
               (rebase-headings md delta opts)))))))))

(defn- lookup-excerpt
  [excerpts slot-id citation]
  (let [candidate-keys (remove nil? [slot-id
                                     (:id citation)
                                     (:source_id citation)])]
    (or (some (fn [k]
                (when (contains? excerpts k)
                  (get excerpts k)))
              candidate-keys)
        (:quote citation))))

(defn- strip-slot-bounds
  [^bytes raw-bytes byte-start byte-end]
  (let [total (alength raw-bytes)
        prev-space? (and (pos? byte-start)
                         (markdown/space-or-tab-byte? (aget raw-bytes (dec byte-start))))
        next-space? (and (< byte-end total)
                         (markdown/space-or-tab-byte? (aget raw-bytes byte-end)))
        next-eol-or-eof? (or (>= byte-end total)
                             (markdown/line-ending-byte? (aget raw-bytes byte-end)))
        next-punct? (and (< byte-end total)
                         (contains? trailing-punct-bytes (aget raw-bytes byte-end)))]
    (cond
      (and prev-space? next-space?) [byte-start (inc byte-end)]
      (and prev-space? (or next-eol-or-eof? next-punct?)) [(dec byte-start) byte-end]
      :else [byte-start byte-end])))

(defn- all-horizontal-space?
  [^bytes raw-bytes start end]
  (loop [i (int start)]
    (cond
      (>= i (int end)) true
      (markdown/space-or-tab-byte? (aget raw-bytes i)) (recur (inc i))
      :else false)))

(defn- merge-adjacent-strip-tokens
  [^bytes raw-bytes tokens]
  (reduce (fn [acc tok]
            (let [prev (peek acc)]
              (if (and prev
                       (= :strip (:kind prev))
                       (= :strip (:kind tok))
                       (all-horizontal-space? raw-bytes (:byte-end prev) (:byte-start tok)))
                (conj (pop acc) (assoc prev :byte-end (:byte-end tok)))
                (conj acc tok))))
          []
          (sort-by (juxt :byte-start :byte-end) tokens)))

(defn- tokens->edits
  [^bytes raw-bytes tokens]
  (mapv (fn [tok]
          (if (= :strip (:kind tok))
            (let [[s e] (strip-slot-bounds raw-bytes (:byte-start tok) (:byte-end tok))]
              {:byte-start s
               :byte-end e
               :replacement ""})
            (select-keys tok [:byte-start :byte-end :replacement])))
        (merge-adjacent-strip-tokens raw-bytes tokens)))

(defn interpolate-slots
  "Replaces `{{ref:id}}` slots in `body` AST-safely (skipping fenced code
  blocks, indented code blocks, and inline code spans):
  - `:transclude` citations (included) interpolate verbatim excerpt text.
  - `:cite`, `:diverge`, `:absence`, and non-included citations strip the slot marker while
    preserving surrounding local prose cleanly (merging adjacent stripped slots
    so edits never overlap)."
  [body scoped-citations excerpts {:keys [parser node-path]
                                   :or {parser (commonmark/parser)
                                        node-path []}}]
  (if (or (nil? body) (string/blank? body))
    (result/ok (or body ""))
    (result/let-ok [^bytes raw-bytes (utf8/->utf8-bytes body)
                    slots (ir/scan-quote-slots body {:parser parser})]
      (if (empty? slots)
        (result/ok body)
        (let [outcome (reduce
                       (fn [acc {:keys [slot-id byte-start byte-end]}]
                         (let [citation (ir/resolve-citation-for-slot scoped-citations slot-id)]
                           (cond
                             (some? citation)
                             (let [disp (:disposition citation)
                                   included? (not (contains? non-included-dispositions disp))
                                   mode (:mode citation)]
                               (if (and included? (= :transclude mode))
                                 (if-let [excerpt (lookup-excerpt excerpts slot-id citation)]
                                   (update acc :tokens conj {:kind :replace
                                                             :byte-start byte-start
                                                             :byte-end byte-end
                                                             :replacement excerpt})
                                   (update acc :errors conj
                                           (result/error :compose/missing-excerpt
                                                         (str "Missing resolved excerpt for transclude slot {{ref:" slot-id "}}")
                                                         (conj node-path :body))))
                                 (update acc :tokens conj {:kind :strip
                                                           :byte-start byte-start
                                                           :byte-end byte-end})))

                             (contains? excerpts slot-id)
                             (update acc :tokens conj {:kind :replace
                                                       :byte-start byte-start
                                                       :byte-end byte-end
                                                       :replacement (get excerpts slot-id)})

                             :else
                             (update acc :errors conj
                                     (result/error :compose/missing-excerpt
                                                   (str "Unresolved quote slot {{ref:" slot-id "}}")
                                                   (conj node-path :body))))))
                       {:tokens [] :errors []}
                       slots)]
          (if (seq (:errors outcome))
            (result/errors (:errors outcome))
            (let [edits (tokens->edits raw-bytes (:tokens outcome))]
              (result/ok (String. (markdown/replace-byte-ranges raw-bytes edits)
                                  StandardCharsets/UTF_8)))))))))

(defn- format-inline-agent-reasons
  [agent-reasons]
  (when (seq agent-reasons)
    (string/join "\n\n" (map :text agent-reasons))))

(defn- append-agent-reasons
  [body inline-agent-reasons]
  (let [extra (format-inline-agent-reasons inline-agent-reasons)]
    (cond
      (and (string/blank? body) (string/blank? extra)) ""
      (string/blank? body) extra
      (string/blank? extra) body
      :else (str body "\n\n" extra))))

(defn- collect-subtree-refs
  [node]
  (let [own-cits (:citations node)
        own-sids (keep :source_id own-cits)
        own-wids (:witness_ids node)
        child-refs (map collect-subtree-refs (:children node))]
    {:source_ids (vec (distinct (concat own-sids (mapcat :source_ids child-refs))))
     :witness_ids (vec (distinct (concat own-wids (mapcat :witness_ids child-refs))))}))

(defn- titled-container?
  [kind title]
  (and (contains? #{:section :combine :synthesize} kind)
       (some? title)
       (not (string/blank? title))))

(defn render-assembled-node
  "Renders an assembled node map recursively into Markdown text.

  Options:
  - `:body-fn` — transforms each node's `:rendered` body (default `identity`).
  - `:trim-title?` — trims heading titles before formatting ATX headings
    (default `false`, preserving raw bytes for synthesis `input_hash` parity)."
  ([assembled-node]
   (render-assembled-node assembled-node {}))
  ([assembled-node {:keys [body-fn trim-title?]
                    :or {body-fn identity trim-title? false}
                    :as opts}]
   (let [kind (:kind assembled-node)
         title (:title assembled-node)
         level (or (:level assembled-node) 1)
         body (body-fn (:rendered assembled-node))
         children (:children assembled-node)
         sep (or (:separator assembled-node) "\n\n")
         heading (when (titled-container? kind title)
                   (format-atx (max 1 (min 6 (long level)))
                               (if trim-title? (string/trim title) title)))
         child-texts (remove string/blank? (map #(render-assembled-node % opts) children))
         parts (cond-> []
                 (some? heading) (conj heading)
                 (not (string/blank? body)) (conj body)
                 (seq child-texts) (conj (string/join sep child-texts)))]
     (string/join "\n\n" parts))))

(defn- classify-with-parent
  [node parent-omitted-by opts]
  (if (some? parent-omitted-by)
    (let [declared (or (:disposition node) :included)
          eff-node (if (= :included declared)
                     (-> node
                         (assoc :disposition :omitted)
                         (update :reasons (fnil conj [])
                                 {:audience :maintainer
                                  :text (str "Pruned with ancestor node " parent-omitted-by ".")}))
                     node)]
      (rationale/classify-node eff-node (dissoc opts :node-classifier)))
    (rationale/classify-node node opts)))

(defn- assemble-node
  [node scoped-citations parent-omitted-by current-level path opts]
  (let [{:keys [excerpts leaf-handlers ctx include-agent-reasons? synth-outputs
                require-synth? parser overflow normalize-atx?]} opts]
    (result/let-ok [cls (result/map-error-path (classify-with-parent node parent-omitted-by opts) path)
                    :let [nid (:id node)
                          kind (:kind node)
                          included? (:included? cls)
                          local-citations (vec (concat (:citations node) scoped-citations))
                          node-level (or (:level node) current-level)
                          clamped-level (max 1 (min 6 (long node-level)))
                          has-heading? (titled-container? kind (:title node))
                          inner-level (if has-heading?
                                        (inc (long node-level))
                                        (long node-level))
                          next-parent-omitted (if included? parent-omitted-by (or parent-omitted-by nid))
                          raw-children (when (vector? (:children node)) (:children node))]
                    child-results (if (seq raw-children)
                                    (result/collect
                                     (map-indexed
                                      (fn [ci child]
                                        (assemble-node child
                                                       local-citations
                                                       next-parent-omitted
                                                       inner-level
                                                       (conj path :children ci)
                                                       opts))
                                      raw-children))
                                    (result/ok []))]
      (let [child-records (into [] (mapcat :records) child-results)
            child-collapsed (into [] (mapcat :collapsed_ids) child-results)
            child-omitted-render (into [] (mapcat :omitted_by_renderer) child-results)
            child-synth (into [] (mapcat :synth_nodes) child-results)
            visible-children (into [] (keep :visible) child-results)
            base-record (assoc cls
                               :kind kind
                               :origin (:origin node)
                               :verification_status (:verification_status node)
                               :traces_to (:traces_to node)
                               :witness_ids (:witness_ids node)
                               :citations (vec (or (:citations node) [])))
            inline-agent (:inline_agent_reasons cls)
            outcome (fn [{:keys [visible record-extra collapsed? omitted-render? synth-meta]}]
                      {:visible visible
                       :records (into [(merge base-record record-extra)] child-records)
                       :collapsed_ids (cond-> child-collapsed collapsed? (conj nid))
                       :omitted_by_renderer (cond-> child-omitted-render omitted-render? (conj nid))
                       :synth_nodes (cond-> child-synth (some? synth-meta) (conj synth-meta))})
            visible-node (fn [base include-agent?]
                           (medley/assoc-some base
                                              :title (:title node)
                                              :agent_reasons (when (and include-agent?
                                                                        include-agent-reasons?
                                                                        (seq inline-agent))
                                                               inline-agent)))
            omit-by-renderer (fn []
                               (result/ok (outcome {:record-extra {:omitted_by_renderer true}
                                                    :omitted-render? true})))]
        (if-not included?
          (result/ok (outcome {}))
          (let [rebase-opts {:parser parser
                             :overflow overflow
                             :normalize-atx? normalize-atx?}
                slot-opts {:parser parser :node-path path}
                render-body (fn [raw-body]
                              (result/let-ok [interp (interpolate-slots raw-body local-citations excerpts slot-opts)]
                                (rebase-to-target-level interp inner-level rebase-opts)))]
            (cond
              ;; Custom extension leaf handler.
              (contains? leaf-handlers kind)
              (let [render-fn (:render-markdown (get leaf-handlers kind))]
                (if (nil? render-fn)
                  (omit-by-renderer)
                  (let [sanitized (rationale/sanitize-node node {:include-agent-reasons? true
                                                                 :agent-reasons (:agent_reasons cls)
                                                                 :keep-node-agent-reasons? true
                                                                 :force-included-disposition? false})
                        render-ctx (assoc ctx
                                          :node-id nid
                                          :heading-level node-level
                                          :include-agent-reasons? include-agent-reasons?
                                          :agent_reasons (:agent_reasons cls)
                                          :excerpts excerpts)
                        rendered-raw (render-fn sanitized render-ctx)]
                    (cond
                      (or (nil? rendered-raw)
                          (and (string? rendered-raw) (string/blank? rendered-raw)))
                      (omit-by-renderer)

                      (not (string? rendered-raw))
                      (result/err :compose/invalid-leaf-render
                                  (str "Leaf handler :render-markdown for " (name kind) " must return a string or nil")
                                  path)

                      :else
                      (result/map-ok
                       (rebase-to-target-level rendered-raw node-level rebase-opts)
                       (fn [rebased]
                         (outcome {:visible (visible-node {:id nid
                                                           :kind kind
                                                           :level node-level
                                                           :rendered rebased}
                                                          true)})))))))

              ;; Section and mechanical combine containers (collapse when empty).
              (contains? #{:section :combine} kind)
              (result/map-ok
               (render-body (:body node))
               (fn [rebased-body]
                 (let [final-body (append-agent-reasons rebased-body inline-agent)]
                   (if (and (empty? visible-children) (string/blank? final-body))
                     (outcome {:record-extra {:collapsed true}
                               :collapsed? true})
                     (outcome {:visible (visible-node (cond-> {:id nid
                                                               :kind kind
                                                               :level clamped-level
                                                               :rendered final-body
                                                               :children visible-children}
                                                        (= kind :combine)
                                                        (assoc :separator (or (:separator node) "\n\n")))
                                                      true)})))))

              ;; Locked synthesis combine node.
              (= kind :synthesize)
              (let [lock-key (or (:lock_id node) nid)
                    child-outputs (into []
                                        (keep (fn [ch]
                                                (let [out (render-assembled-node ch)]
                                                  (when-not (string/blank? out)
                                                    {:id (:id ch)
                                                     :output out}))))
                                        visible-children)
                    refs (collect-subtree-refs node)
                    synth-meta (medley/assoc-some {:node_id lock-key
                                                   :id nid
                                                   :prompt (:prompt node)
                                                   :model (:model node)
                                                   :params (or (:params node) {})
                                                   :inputs child-outputs
                                                   :source_ids (:source_ids refs)
                                                   :witness_ids (:witness_ids refs)}
                                                  :title (:title node))
                    locked-out (or (get synth-outputs lock-key)
                                   (get synth-outputs nid))]
                (cond
                  (and require-synth? (nil? locked-out))
                  (result/err :compose/missing-synth-output
                              (str "Missing fresh locked synthesis output for node " lock-key)
                              path)

                  (nil? locked-out)
                  (result/ok (outcome {:visible (visible-node {:id nid
                                                               :kind :synthesize
                                                               :level clamped-level
                                                               :synth_status :missing
                                                               :rendered ""
                                                               :children visible-children}
                                                              false)
                                       :synth-meta synth-meta}))

                  :else
                  (result/map-ok
                   (rebase-to-target-level locked-out inner-level rebase-opts)
                   (fn [rebased]
                     (outcome {:visible (visible-node {:id nid
                                                       :kind :synthesize
                                                       :level clamped-level
                                                       :synth_status :fresh
                                                       :rendered (append-agent-reasons rebased inline-agent)}
                                                      true)
                               :synth-meta synth-meta})))))

              ;; Built-in leaf nodes: prose, excerpt, observation, bibliographic.
              :else
              (let [raw-body (case kind
                               :prose (:body node)
                               :excerpt (or (:body node)
                                            (lookup-excerpt excerpts
                                                            (or (:citation_id node) (:source_id node))
                                                            node)
                                            "")
                               :observation (or (:body node) (:title node) "")
                               :bibliographic (or (:body node) (:title node) ""))]
                (result/map-ok
                 (render-body raw-body)
                 (fn [rebased-body]
                   (let [final-body (append-agent-reasons rebased-body inline-agent)]
                     (if (string/blank? final-body)
                       (outcome {})
                       (outcome {:visible (visible-node {:id nid
                                                         :kind kind
                                                         :level clamped-level
                                                         :rendered final-body}
                                                        true)})))))))))))))

(defn assemble
  "Deterministically assembles a validated `citena.ir` document into a pure
  composed document context ready for `citena.synth` and `citena.emit`.

  Options:
  - `:excerpts` — map of `{ref-id-or-source-id verbatim-string}`.
  - `:leaf-handlers` — map of `leaf-kind -> {:schema ... :render-markdown (fn [node ctx] str-or-nil)}`.
  - `:extension-keys` — optional collection of extra keyword keys permitted on IR nodes/documents.
  - `:known-refs` — optional set/collection of valid `{{ref:id}}` reference IDs known outside node citations.
  - `:node-classifier` — optional `(fn [node ctx] nil | {:disposition :included|:omitted :reason ...})`.
  - `:ctx` — optional caller context map passed to `:node-classifier` and `:render-markdown`.
  - `:include-agent-reasons?` — emit `:agent` reasons inline when true (default `false`).
  - `:base-level` — starting heading level for top-level sections (default `1`).
  - `:overflow` — heading rebasing overflow mode `:clamp` (default) or `:error`.
  - `:normalize-atx?` — convert all Setext headings to ATX (default `false`).
  - `:synth-outputs` — map of `{node-id-or-lock-id locked-markdown-string}`.
  - `:require-synth?` — fail on missing synthesis outputs when true (default `false`).
  - `:show-private` — disable `citena.privacy` redaction when true (default `false`).
  - `:parsers` — format-indexed `citena.parser/ContentParser` map."
  ([ir-doc]
   (assemble ir-doc {}))
  ([ir-doc {:keys [excerpts leaf-handlers extension-keys known-refs ctx include-agent-reasons? base-level
                   overflow normalize-atx? synth-outputs require-synth? parser
                   node-classifier show-private]
            :or {excerpts {}
                 leaf-handlers {}
                 ctx {}
                 include-agent-reasons? false
                 base-level 1
                 overflow :clamp
                 normalize-atx? false
                 synth-outputs {}
                 require-synth? false
                 show-private false
                 parser (commonmark/parser)}}]
   (result/let-ok [valid-ir (ir/validate ir-doc {:leaf-handlers leaf-handlers
                                                 :extension-keys extension-keys
                                                 :known-refs known-refs
                                                 :parser parser})
                   :let [assemble-opts {:excerpts excerpts
                                        :leaf-handlers leaf-handlers
                                        :node-classifier node-classifier
                                        :ctx ctx
                                        :include-agent-reasons? (true? include-agent-reasons?)
                                        :overflow overflow
                                        :normalize-atx? (true? normalize-atx?)
                                        :synth-outputs synth-outputs
                                        :require-synth? (true? require-synth?)
                                        :show-private (true? show-private)
                                        :parser parser}]
                   outcomes (result/collect
                             (map-indexed (fn [idx node]
                                            (assemble-node node
                                                           (vec (:citations valid-ir))
                                                           nil
                                                           base-level
                                                           [:nodes idx]
                                                           assemble-opts))
                                          (:nodes valid-ir)))]
     (let [records (into [] (mapcat :records) outcomes)]
       (result/ok {:tree (into [] (keep :visible) outcomes)
                   :records records
                   :collapsed_ids (into [] (mapcat :collapsed_ids) outcomes)
                   :omitted_by_renderer (into [] (mapcat :omitted_by_renderer) outcomes)
                   :synth_nodes (into [] (mapcat :synth_nodes) outcomes)
                   :rationale (rationale/summarize-records records {:show-private show-private})
                   :counts (rationale/disposition-counts records)
                   :ir valid-ir})))))