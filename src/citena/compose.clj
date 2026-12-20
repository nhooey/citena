(ns citena.compose
  "Pure deterministic tree assembly, disposition pruning, `:leaf-handlers`
  Markdown projection, AST-safe `{{ref:id}}` quote interpolation, ATX/Setext
  heading rebasing, and recursive empty-section collapsing."
  (:require
   [citena.ir :as ir]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.privacy :as privacy]
   [citena.rationale :as rationale]
   [citena.result :as result]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)))

(def ^:private non-included-dispositions
  #{:omitted :rejected :superseded})

(def ^:private trailing-punct-bytes
  #{(byte \.) (byte \,) (byte \;) (byte \:) (byte \!) (byte \?) (byte \)) (byte \])})

(defn- horizontal-space-byte?
  [b]
  (or (== b 0x20) (== b 0x09)))

(defn- eol-byte?
  [b]
  (or (== b 0x0A) (== b 0x0D)))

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
  `citena.markdown/extract-headings` AST byte spans (never regex substitution),
  leaving `#` lines inside fenced code blocks completely untouched.

  Options:
  - `:parser` — `MarkdownParser` instance (default `(commonmark/parser)`).
  - `:overflow` — `:clamp` (default, clamps to H1..H6) or `:error` (returns
    `:compose/heading-level-overflow` when any target level falls outside 1..6).
  - `:normalize-atx?` — when true, converts Setext headings to ATX even at
    H1/H2 (default `false`; Setext headings shifted past H2 always convert to
    ATX)."
  ([md delta]
   (rebase-headings md delta {}))
  ([md delta {:keys [parser overflow normalize-atx?]
              :or {parser (commonmark/parser)
                   overflow :clamp
                   normalize-atx? false}}]
   (cond
     (not (string? md))
     (result/err :compose/invalid-markdown "Markdown content must be a string")

     (not (#{:clamp :error} overflow))
     (result/err :compose/invalid-overflow-mode
                 "heading :overflow mode must be :clamp or :error")

     :else
     (result/bind
      (markdown/->utf8-bytes md)
      (fn [^bytes raw-bytes]
        (result/bind
         (markdown/extract-headings parser raw-bytes)
         (fn [headings]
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
                   (result/ok (String. updated StandardCharsets/UTF_8)))))))))))))

(defn- rebase-to-target-level
  [md target-level opts]
  (if (or (nil? md) (string/blank? md))
    (result/ok "")
    (let [parser (or (:parser opts) (commonmark/parser))]
      (result/bind
       (markdown/extract-headings parser md)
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
                                     (:citation_id citation)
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
                         (horizontal-space-byte? (aget raw-bytes (dec byte-start))))
        next-space? (and (< byte-end total)
                         (horizontal-space-byte? (aget raw-bytes byte-end)))
        next-eol-or-eof? (or (>= byte-end total)
                             (eol-byte? (aget raw-bytes byte-end)))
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
      (horizontal-space-byte? (aget raw-bytes i)) (recur (inc i))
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
    (result/bind
     (markdown/->utf8-bytes body)
     (fn [^bytes raw-bytes]
       (result/bind
        (ir/scan-quote-slots body {:parser parser})
        (fn [slots]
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
                                      StandardCharsets/UTF_8))))))))))))

(defn- sanitize-citation-for-handler
  [citation]
  (let [base (dissoc citation :reasons :rejected_alternatives :maintainer_reasons :classifier_reason)
        agent-only (when (vector? (:reasons citation))
                     (filterv #(= :agent (:audience %)) (:reasons citation)))]
    (if (seq agent-only)
      (assoc base :reasons agent-only)
      base)))

(defn- sanitize-node-for-handler
  [node agent-reasons]
  (let [agent-only (when (vector? (:reasons node))
                     (filterv #(= :agent (:audience %)) (:reasons node)))
        sanitized-cits (when (vector? (:citations node))
                         (into []
                               (comp (filter #(or (not (map? %))
                                                  (not (contains? % :disposition))
                                                  (= :included (:disposition %))))
                                     (map #(if (map? %)
                                             (sanitize-citation-for-handler %)
                                             %)))
                               (:citations node)))
        base (cond-> (dissoc node :reasons :rejected_alternatives :maintainer_reasons :classifier_reason)
               (vector? sanitized-cits) (assoc :citations sanitized-cits))]
    (cond-> base
      (seq agent-only) (assoc :reasons agent-only)
      (seq agent-reasons) (assoc :agent_reasons agent-reasons))))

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

(defn- render-child-output
  [assembled-node]
  (let [kind (:kind assembled-node)
        title (:title assembled-node)
        level (or (:level assembled-node) 1)
        body (:rendered assembled-node)
        children (:children assembled-node)
        sep (or (:separator assembled-node) "\n\n")
        heading (when (titled-container? kind title)
                  (format-atx (max 1 (min 6 level)) title))
        child-texts (remove string/blank? (map render-child-output children))
        parts (cond-> []
                (some? heading) (conj heading)
                (not (string/blank? body)) (conj body)
                (seq child-texts) (conj (string/join sep child-texts)))]
    (string/join "\n\n" parts)))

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
                require-synth? parser overflow normalize-atx?]} opts
        cls-res (classify-with-parent node parent-omitted-by opts)]
    (if (result/err? cls-res)
      (result/map-error-path cls-res path)
      (let [cls (:value cls-res)
            nid (:id node)
            kind (:kind node)
            included? (:included? cls)
            local-citations (vec (concat (:citations node) scoped-citations))
            node-level (or (:level node) current-level)
            has-heading? (titled-container? kind (:title node))
            child-level (if has-heading?
                          (inc (long node-level))
                          (long node-level))
            body-level (if has-heading?
                         (inc (long node-level))
                         (long node-level))
            next-parent-omitted (if included? parent-omitted-by (or parent-omitted-by nid))
            raw-children (when (vector? (:children node)) (:children node))
            children-res (if (seq raw-children)
                           (result/collect
                            (map-indexed
                             (fn [ci child]
                               (assemble-node child
                                              local-citations
                                              next-parent-omitted
                                              child-level
                                              (conj path :children ci)
                                              opts))
                             raw-children))
                           (result/ok []))]
        (if (result/err? children-res)
          children-res
          (let [child-results (:value children-res)
                child-records (into [] (mapcat :records) child-results)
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
                                   :citations (vec (or (:citations node) [])))]
            (if-not included?
              (result/ok {:visible nil
                          :records (into [base-record] child-records)
                          :collapsed_ids child-collapsed
                          :omitted_by_renderer child-omitted-render
                          :synth_nodes child-synth})
              (let [inline-agent (:inline_agent_reasons cls)
                    rebase-opts {:parser parser
                                 :overflow overflow
                                 :normalize-atx? normalize-atx?}
                    slot-opts {:parser parser :node-path path}
                    render-body (fn [raw-body]
                                  (result/bind
                                   (interpolate-slots raw-body local-citations excerpts slot-opts)
                                   (fn [interp]
                                     (rebase-to-target-level interp body-level rebase-opts))))]
                (cond
                  ;; Custom extension leaf handler.
                  (contains? leaf-handlers kind)
                  (let [handler (get leaf-handlers kind)
                        render-fn (:render-markdown handler)]
                    (if (nil? render-fn)
                      (result/ok {:visible nil
                                  :records (into [(assoc base-record :omitted_by_renderer true)] child-records)
                                  :collapsed_ids child-collapsed
                                  :omitted_by_renderer (conj child-omitted-render nid)
                                  :synth_nodes child-synth})
                      (let [sanitized (sanitize-node-for-handler node (:agent_reasons cls))
                            render-ctx (assoc ctx
                                              :node-id nid
                                              :heading-level node-level
                                              :include-agent-reasons? include-agent-reasons?
                                              :agent_reasons (:agent_reasons cls)
                                              :excerpts excerpts)
                            rendered-raw (render-fn sanitized render-ctx)]
                        (cond
                          (nil? rendered-raw)
                          (result/ok {:visible nil
                                      :records (into [(assoc base-record :omitted_by_renderer true)] child-records)
                                      :collapsed_ids child-collapsed
                                      :omitted_by_renderer (conj child-omitted-render nid)
                                      :synth_nodes child-synth})

                          (not (string? rendered-raw))
                          (result/err :compose/invalid-leaf-render
                                      (str "Leaf handler :render-markdown for " (name kind) " must return a string or nil")
                                      path)

                          (string/blank? rendered-raw)
                          (result/ok {:visible nil
                                      :records (into [(assoc base-record :omitted_by_renderer true)] child-records)
                                      :collapsed_ids child-collapsed
                                      :omitted_by_renderer (conj child-omitted-render nid)
                                      :synth_nodes child-synth})

                          :else
                          (result/map-ok
                           (rebase-to-target-level rendered-raw node-level rebase-opts)
                           (fn [rebased]
                             {:visible (medley/assoc-some {:id nid
                                                           :kind kind
                                                           :level node-level
                                                           :rendered rebased}
                                                          :title (:title node)
                                                          :agent_reasons (when (and include-agent-reasons? (seq inline-agent))
                                                                           inline-agent))
                              :records (into [base-record] child-records)
                              :collapsed_ids child-collapsed
                              :omitted_by_renderer child-omitted-render
                              :synth_nodes child-synth}))))))

                  ;; Section container (recursively collapses when empty).
                  (= kind :section)
                  (result/map-ok
                   (render-body (:body node))
                   (fn [rebased-body]
                     (let [final-body (append-agent-reasons rebased-body inline-agent)
                           empty-section? (and (empty? visible-children)
                                               (string/blank? final-body))]
                       (if empty-section?
                         {:visible nil
                          :records (into [(assoc base-record :collapsed true)] child-records)
                          :collapsed_ids (conj child-collapsed nid)
                          :omitted_by_renderer child-omitted-render
                          :synth_nodes child-synth}
                         {:visible (medley/assoc-some {:id nid
                                                       :kind :section
                                                       :level (max 1 (min 6 (long node-level)))
                                                       :rendered final-body
                                                       :children visible-children}
                                                      :title (:title node)
                                                      :agent_reasons (when (and include-agent-reasons? (seq inline-agent))
                                                                       inline-agent))
                          :records (into [base-record] child-records)
                          :collapsed_ids child-collapsed
                          :omitted_by_renderer child-omitted-render
                          :synth_nodes child-synth}))))

                  ;; Mechanical combine container.
                  (= kind :combine)
                  (result/map-ok
                   (render-body (:body node))
                   (fn [rebased-body]
                     (let [final-body (append-agent-reasons rebased-body inline-agent)
                           empty-combine? (and (empty? visible-children)
                                               (string/blank? final-body))]
                       (if empty-combine?
                         {:visible nil
                          :records (into [(assoc base-record :collapsed true)] child-records)
                          :collapsed_ids (conj child-collapsed nid)
                          :omitted_by_renderer child-omitted-render
                          :synth_nodes child-synth}
                         {:visible (medley/assoc-some {:id nid
                                                       :kind :combine
                                                       :level (max 1 (min 6 (long node-level)))
                                                       :separator (or (:separator node) "\n\n")
                                                       :rendered final-body
                                                       :children visible-children}
                                                      :title (:title node)
                                                      :agent_reasons (when (and include-agent-reasons? (seq inline-agent))
                                                                       inline-agent))
                          :records (into [base-record] child-records)
                          :collapsed_ids child-collapsed
                          :omitted_by_renderer child-omitted-render
                          :synth_nodes child-synth}))))

                  ;; Locked synthesis combine node.
                  (= kind :synthesize)
                  (let [lock-key (or (:lock_id node) nid)
                        child-outputs (into []
                                            (keep (fn [ch]
                                                    (let [out (render-child-output ch)]
                                                      (when-not (string/blank? out)
                                                        {:id (:id ch)
                                                         :output out}))))
                                            visible-children)
                        refs (collect-subtree-refs node)
                        synth-meta (cond-> {:node_id lock-key
                                            :id nid
                                            :prompt (:prompt node)
                                            :model (:model node)
                                            :params (or (:params node) {})
                                            :inputs child-outputs
                                            :source_ids (:source_ids refs)
                                            :witness_ids (:witness_ids refs)}
                                     (some? (:title node)) (assoc :title (:title node)))
                        locked-out (or (get synth-outputs lock-key)
                                       (get synth-outputs nid))]
                    (cond
                      (and require-synth? (nil? locked-out))
                      (result/err :compose/missing-synth-output
                                  (str "Missing fresh locked synthesis output for node " lock-key)
                                  path)

                      (nil? locked-out)
                      (result/ok {:visible (cond-> {:id nid
                                                    :kind :synthesize
                                                    :level (max 1 (min 6 (long node-level)))
                                                    :synth_status :missing
                                                    :rendered ""
                                                    :children visible-children}
                                             (some? (:title node)) (assoc :title (:title node)))
                                  :records (into [base-record] child-records)
                                  :collapsed_ids child-collapsed
                                  :omitted_by_renderer child-omitted-render
                                  :synth_nodes (conj child-synth synth-meta)})

                      :else
                      (result/map-ok
                       (rebase-to-target-level locked-out body-level rebase-opts)
                       (fn [rebased]
                         (let [final-body (append-agent-reasons rebased inline-agent)]
                           {:visible (medley/assoc-some {:id nid
                                                         :kind :synthesize
                                                         :level (max 1 (min 6 (long node-level)))
                                                         :synth_status :fresh
                                                         :rendered final-body}
                                                        :title (:title node)
                                                        :agent_reasons (when (and include-agent-reasons? (seq inline-agent))
                                                                         inline-agent))
                            :records (into [base-record] child-records)
                            :collapsed_ids child-collapsed
                            :omitted_by_renderer child-omitted-render
                            :synth_nodes (conj child-synth synth-meta)})))))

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
                           {:visible nil
                            :records (into [base-record] child-records)
                            :collapsed_ids child-collapsed
                            :omitted_by_renderer child-omitted-render
                            :synth_nodes child-synth}
                           {:visible (medley/assoc-some {:id nid
                                                         :kind kind
                                                         :level (max 1 (min 6 (long node-level)))
                                                         :rendered final-body}
                                                        :title (:title node)
                                                        :agent_reasons (when (and include-agent-reasons? (seq inline-agent))
                                                                         inline-agent))
                            :records (into [base-record] child-records)
                            :collapsed_ids child-collapsed
                            :omitted_by_renderer child-omitted-render
                            :synth_nodes child-synth}))))))))))))))

(defn- build-rationale-summary
  [records opts]
  (let [by-disp (group-by :disposition records)
        included-with-maint (filterv (fn [r]
                                       (and (:included? r)
                                            (or (seq (:maintainer_reasons r))
                                                (some #(seq (:maintainer_reasons %))
                                                      (:citation_reasons r)))))
                                     records)
        non-included (filterv #(not (:included? %)) records)
        cit-reasons (into [] (mapcat :citation_reasons) records)
        non-inc-cits (into [] (mapcat :non_included_citations) records)
        rej-alts (into [] (mapcat :rejected_alternatives) records)]
    (privacy/redact-provenance
     {:included_maintainer_reasons included-with-maint
      :non_included non-included
      :omitted (vec (get by-disp :omitted []))
      :rejected (vec (get by-disp :rejected []))
      :superseded (vec (get by-disp :superseded []))
      :citation_reasons cit-reasons
      :non_included_citations non-inc-cits
      :rejected_alternatives rej-alts}
     opts)))

(defn- build-counts
  [records]
  (let [freqs (frequencies (map :disposition records))]
    (into (array-map)
          (map (fn [k] [k (get freqs k 0)]))
          [:included :omitted :rejected :superseded])))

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
  - `:parser` — `MarkdownParser` instance (default `(commonmark/parser)`)."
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
   (result/bind
    (ir/validate ir-doc {:leaf-handlers leaf-handlers
                         :extension-keys extension-keys
                         :known-refs known-refs
                         :parser parser})
    (fn [valid-ir]
      (let [assemble-opts {:excerpts excerpts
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
        (result/map-ok
         (result/collect
          (map-indexed (fn [idx node]
                         (assemble-node node
                                        (vec (:citations valid-ir))
                                        nil
                                        base-level
                                        [:nodes idx]
                                        assemble-opts))
                       (:nodes valid-ir)))
         (fn [outcomes]
           (let [visible-tree (into [] (keep :visible) outcomes)
                 records (into [] (mapcat :records) outcomes)
                 collapsed-ids (into [] (mapcat :collapsed_ids) outcomes)
                 omitted-by-renderer (into [] (mapcat :omitted_by_renderer) outcomes)
                 synth-nodes (into [] (mapcat :synth_nodes) outcomes)]
             {:tree visible-tree
              :records records
              :collapsed_ids collapsed-ids
              :omitted_by_renderer omitted-by-renderer
              :synth_nodes synth-nodes
              :rationale (build-rationale-summary records {:show-private show-private})
              :counts (build-counts records)
              :ir valid-ir}))))))))