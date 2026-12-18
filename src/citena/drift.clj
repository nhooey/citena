(ns citena.drift
  "Strictly deterministic 4-state drift classifier, rejected-passage revision
  detector, `:watch` gap checker, and unified diff generator.

  This namespace operates strictly offline over a caller-supplied
  `:source-store` function and never imports or invokes fuzzy recovery
  (`citena.recovery`)."
  (:require
   [citena.anchor :as anchor]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [clojure.string :as string])
  (:import
   (com.github.difflib DiffUtils UnifiedDiffUtils)
   (java.nio.file FileSystems Path)))

(def classification-table
  "Maps `[file-match? container-exact-match? container-norm-match? quote-match?]`
  to `{:status :reason :rewrap_only}`."
  {[true  true  true  true]  {:status :fresh          :reason :unchanged     :rewrap_only false}
   [false true  true  true]  {:status :ambient-update :reason :ambient-edit  :rewrap_only false}
   [true  false true  true]  {:status :context-drift  :reason :rewrap-only   :rewrap_only true}
   [false false true  true]  {:status :context-drift  :reason :rewrap-only   :rewrap_only true}
   [true  false false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [false false false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [true  true  false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [false true  false true]  {:status :context-drift  :reason :semantic-edit :rewrap_only false}
   [true  true  true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false true  true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [true  false true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false false true  false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [true  false false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false false false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [true  true  false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}
   [false true  false false] {:status :quote-drift    :reason :quote-changed :rewrap_only false}})

(def ^:private anchor-error->reason
  {:anchor/missing-container :missing-container
   :anchor/ambiguous-container :ambiguous-container
   :anchor/missing-span :missing-span
   :anchor/ambiguous-span :ambiguous-span
   :anchor/border-mismatch :border-mismatch
   :anchor/unsupported-container :invalid-anchor
   :anchor/invalid-container :invalid-anchor
   :anchor/invalid-span :invalid-anchor
   :anchor/invalid-match-mode :invalid-anchor})

(defn classify-hashes
  "Pure lookup into `classification-table` for the 4-boolean hash match tuple."
  [file-match? container-exact-match? container-norm-match? quote-match?]
  (get classification-table
       [(boolean file-match?)
        (boolean container-exact-match?)
        (boolean container-norm-match?)
        (boolean quote-match?)]))

(defn unified-diff
  "Builds a unified diff map using `io.github.java-diff-utils/java-diff-utils`."
  [label expected-text actual-text]
  (let [orig-str (or expected-text "")
        new-str (or actual-text "")
        orig-lines (vec (string/split orig-str #"\r?\n" -1))
        new-lines (vec (string/split new-str #"\r?\n" -1))
        patch (DiffUtils/diff orig-lines new-lines)
        safe-label (or label "document")
        diff-lines (vec (UnifiedDiffUtils/generateUnifiedDiff
                         (str "pinned/" safe-label)
                         (str "current/" safe-label)
                         orig-lines
                         patch
                         3))]
    {:expected orig-str
     :actual new-str
     :diff (string/join "\n" diff-lines)
     :lines diff-lines}))

(defn- resolve-drift-opts
  [opts]
  (let [cfg (defaults/section :drift)
        privacy-cfg (defaults/section :privacy)
        raw-fail-on (if (contains? opts :fail-on)
                      (:fail-on opts)
                      (:fail_on cfg))]
    {:strict? (boolean (if (contains? opts :strict?)
                         (:strict? opts)
                         (:strict cfg)))
     :fail-on (into #{} (map keyword) raw-fail-on)
     :watch-gaps? (boolean (if (contains? opts :watch-gaps?)
                             (:watch-gaps? opts)
                             (:watch_gaps cfg)))
     :show-private (true? (if (contains? opts :show-private)
                            (:show-private opts)
                            (:show_private privacy-cfg)))
     :parser (or (:parser opts) (commonmark/parser))}))

(defn merge-source-overlay
  "Resolves a citation map against an optional `sources` catalog map
  (`source_id` -> entry), merging claim-level `:path`, `:container`, `:span`,
  and `:hashes` overlays over base source defaults."
  [sources-map citation]
  (let [source-id (:source_id citation)
        entry (get sources-map source-id)]
    (if (and (some? sources-map) (nil? entry))
      (result/err :drift/source-missing
                  (str "Unknown source_id: " source-id)
                  [:source_id])
      (let [witness (:witness entry)
            merged-path (or (:path citation)
                            (:path entry)
                            (:path witness))
            merged-container (if (contains? citation :container)
                               (:container citation)
                               (:container entry))
            merged-span (if (contains? citation :span)
                          (:span citation)
                          (:span entry))
            merged-hashes (if (contains? citation :hashes)
                            (:hashes citation)
                            (:hashes entry))]
        (result/ok
         (cond-> {:source_id source-id
                  :disposition (:disposition citation)
                  :citation_id (:citation_id citation)
                  :pinned_text (:pinned_text citation)
                  :pinned_container_text (:pinned_container_text citation)}
           (some? witness) (assoc :witness witness)
           (some? merged-path) (assoc :path merged-path)
           (some? merged-container) (assoc :container merged-container)
           (some? merged-span) (assoc :span merged-span)
           (some? merged-hashes) (assoc :hashes merged-hashes)))))))

(defn- failed-item?
  [status {:keys [strict? fail-on]}]
  (boolean (or (contains? fail-on status)
               (and strict? (= status :context-drift)))))

(defn- rejected-alert?
  [disposition status]
  (boolean (and (= disposition :rejected)
                (#{:context-drift :quote-drift} status))))

(defn- maybe-redact-item
  [item show-private]
  (privacy/redact-diff item {:show-private show-private}))

(defn- witness-summary
  [witness]
  (when (map? witness)
    (select-keys witness [:witness_id :kind :path :visibility :private :copyrighted])))

(defn- build-drift-item
  [{:keys [citation_id source_id path disposition witness whole-file?
           status reason rewrap-only? message pinned-hashes observed-hashes diff]}
   {:keys [show-private] :as opts}]
  (let [base (cond-> {:source_id source_id
                      :status status
                      :reason reason
                      :failed (failed-item? status opts)}
               (some? citation_id) (assoc :citation_id citation_id)
               (some? path) (assoc :path path)
               (some? disposition) (assoc :disposition disposition)
               (some? witness) (assoc :witness (witness-summary witness))
               (some? rewrap-only?) (assoc :rewrap_only rewrap-only?)
               (some? whole-file?) (assoc :whole_file whole-file?)
               (rejected-alert? disposition status) (assoc :rejected_alert true)
               (some? message) (assoc :message message)
               (some? pinned-hashes) (assoc :pinned_hashes pinned-hashes)
               (seq observed-hashes) (assoc :observed_hashes observed-hashes)
               (some? diff) (assoc :diff diff))]
    (maybe-redact-item base show-private)))

(defn- current-container-text
  [parser raw-bytes container]
  (when (some? container)
    (let [parsed (result/bind (markdown/parse-containers parser raw-bytes)
                              #(anchor/locate-container % container))]
      (when (result/ok? parsed)
        (:text (:value parsed))))))

(defn- expected-text-for-diff
  [overlay]
  (or (:pinned_container_text overlay)
      (:pinned_text overlay)
      (get-in overlay [:span :exact])
      ""))

(def ^:private redacted-anchor-messages
  {:missing-container "Anchor container not found"
   :ambiguous-container "Anchor container matched multiple candidates"
   :missing-span "Anchor span not found"
   :ambiguous-span "Anchor span matched multiple occurrences"
   :border-mismatch "Anchor span borders did not match"
   :invalid-anchor "Anchor specification is invalid"})

(defn- private-redacted?
  [overlay opts]
  (and (not (:show-private opts))
       (privacy/private-witness? (:witness overlay))))

(defn- evaluate-resolved-overlay
  [overlay source-store opts]
  (let [{:keys [source_id path container span hashes]} overlay
        whole-file? (nil? container)
        common (select-keys overlay [:citation_id :source_id :path :disposition :witness])
        redact? (private-redacted? overlay opts)
        raw-source (when source-store (source-store source_id path overlay))]
    (cond
      (nil? raw-source)
      (build-drift-item
       (merge common
              {:whole-file? whole-file?
               :status :quote-drift
               :reason :missing-file
               :message (if redact?
                          (str "Source document unavailable for " source_id)
                          (str "Source document unavailable for " source_id (when path (str ":" path))))
               :pinned-hashes hashes})
       opts)

      (nil? span)
      (build-drift-item
       (merge common
              {:whole-file? whole-file?
               :status :quote-drift
               :reason :invalid-anchor
               :message "Citation anchor is missing required :span selector"
               :pinned-hashes hashes})
       opts)

      (nil? hashes)
      (build-drift-item
       (merge common
              {:whole-file? whole-file?
               :status :quote-drift
               :reason :invalid-anchor
               :message "Citation anchor is missing required :hashes"
               :pinned-hashes hashes})
       opts)

      :else
      (let [bytes-res (markdown/->utf8-bytes raw-source)]
        (if (result/err? bytes-res)
          (build-drift-item
           (merge common
                  {:whole-file? whole-file?
                   :status :quote-drift
                   :reason :missing-file
                   :message (if redact?
                              "Source document encoding is invalid"
                              (-> bytes-res :errors first :message))
                   :pinned-hashes hashes})
           opts)
          (let [^bytes raw-bytes (:value bytes-res)
                observed-file-sha (hash/sha256-bytes raw-bytes)
                anchor-res (anchor/resolve-anchor raw-bytes
                                                  {:container container :span span}
                                                  {:parser (:parser opts)})]
            (if (result/err? anchor-res)
              (let [err-info (first (:errors anchor-res))
                    reason (get anchor-error->reason (:code err-info) :invalid-anchor)
                    actual-text (if-let [ctext (current-container-text (:parser opts) raw-bytes container)]
                                  ctext
                                  (result/unwrap-or (markdown/decode-utf8 raw-bytes) ""))
                    diff (unified-diff (or path source_id)
                                       (expected-text-for-diff overlay)
                                       actual-text)]
                (build-drift-item
                 (merge common
                        {:whole-file? whole-file?
                         :status :quote-drift
                         :reason reason
                         :message (if redact?
                                    (get redacted-anchor-messages reason "Anchor resolution failed")
                                    (:message err-info))
                         :pinned-hashes hashes
                         :observed-hashes {:file_sha256 observed-file-sha}
                         :diff diff})
                 opts))
              (let [{:keys [hashes container quote] :as resolved} (:value anchor-res)
                    observed-hashes hashes
                    pinned-hashes (:hashes overlay)
                    file-match? (= (:file_sha256 pinned-hashes)
                                   (:file_sha256 observed-hashes))
                    quote-match? (= (:quote_sha256 pinned-hashes)
                                    (:quote_sha256 observed-hashes))
                    container-exact-match? (if whole-file?
                                             true
                                             (= (:container_exact_sha256 pinned-hashes)
                                                (:container_exact_sha256 observed-hashes)))
                    container-norm-match? (if whole-file?
                                            true
                                            (= (:container_norm_sha256 pinned-hashes)
                                               (:container_norm_sha256 observed-hashes)))
                    {:keys [status reason rewrap_only]}
                    (classify-hashes file-match?
                                     container-exact-match?
                                     container-norm-match?
                                     quote-match?)
                    diff (when (= status :quote-drift)
                           (let [expected (or (:pinned_container_text overlay)
                                              (:pinned_text overlay)
                                              (get-in overlay [:span :exact])
                                              "")
                                 actual (if (some? (:pinned_container_text overlay))
                                          (or (:text container) (:target_text resolved))
                                          quote)]
                             (unified-diff (or path source_id) expected actual)))]
                (build-drift-item
                 (merge common
                        {:whole-file? whole-file?
                         :status status
                         :reason reason
                         :rewrap-only? rewrap_only
                         :pinned-hashes pinned-hashes
                         :observed-hashes observed-hashes
                         :diff diff})
                 opts)))))))))

(defn evaluate-citation
  "Evaluates a single citation against `sources-map` (may be nil for
  self-contained citations) and offline `source-store` `(fn [source-id path overlay])`."
  ([citation sources-map source-store]
   (evaluate-citation citation sources-map source-store {}))
  ([citation sources-map source-store opts]
   (let [resolved-opts (resolve-drift-opts opts)
         overlay-res (merge-source-overlay sources-map citation)]
     (if (result/err? overlay-res)
       (let [err-info (first (:errors overlay-res))]
         (build-drift-item
          (cond-> {:source_id (:source_id citation)
                   :status :quote-drift
                   :reason :source-missing
                   :message (:message err-info)}
            (some? (:citation_id citation)) (assoc :citation_id (:citation_id citation))
            (some? (:path citation)) (assoc :path (:path citation))
            (some? (:disposition citation)) (assoc :disposition (:disposition citation))
            (some? (:hashes citation)) (assoc :pinned_hashes (:hashes citation)))
          resolved-opts))
       (evaluate-resolved-overlay (:value overlay-res) source-store resolved-opts)))))

(defn- normalize-glob-path
  ^Path [^String p]
  (.getPath (FileSystems/getDefault) (string/replace p "\\" "/") (into-array String [])))

(defn- single-step-glob-variants
  [^String cur]
  (let [prefix-variant (when (string/starts-with? cur "**/")
                         [(subs cur 3)])
        mid-variants (loop [from 0
                            acc []]
                       (let [idx (.indexOf cur "/**/" (int from))]
                         (if (neg? idx)
                           acc
                           (recur (inc idx)
                                  (conj acc (str (subs cur 0 idx)
                                                 "/"
                                                 (subs cur (+ idx 4))))))))]
    (concat prefix-variant mid-variants)))

(def ^:private max-glob-variants 32)

(defn- collapse-repeated-globstars
  [^String pattern]
  (string/replace pattern #"(/\*\*){2,}/" "/**/"))

(defn- glob-variants
  "Expands `**/` segments (collapsing repeated globstars and bounding output)
  so zero-or-more directory matching aligns with standard glob semantics under
  Java NIO `PathMatcher`."
  [^String pattern]
  (let [normalized-pattern (collapse-repeated-globstars pattern)]
    (loop [pending [normalized-pattern]
           seen #{normalized-pattern}]
      (if (or (empty? pending) (>= (count seen) max-glob-variants))
        (vec seen)
        (let [cur (first pending)
              budget (- max-glob-variants (count seen))
              fresh (take budget (remove seen (single-step-glob-variants cur)))]
          (recur (into (subvec pending 1) fresh)
                 (into seen fresh)))))))

(defn- glob-matches?
  [^String pattern ^String path]
  (let [fs (FileSystems/getDefault)
        normalized (normalize-glob-path path)]
    (boolean (some #(.matches (.getPathMatcher fs (str "glob:" %)) normalized)
                   (glob-variants pattern)))))

(defn- entry-sha256
  [v]
  (cond
    (and (string? v) (re-matches #"^sha256:[0-9a-f]{64}$" v)) v
    (bytes? v) (hash/sha256-bytes v)
    (string? v) (hash/sha256-string v)
    :else nil))

(defn detect-watch-gaps
  "Compares upstream file inventories against declared `:watch` rules to surface
  untriaged `:added` and `:modified` files not yet pinned.

  Each watch entry is `{:source_id ... :patterns [\"docs/**/*.md\"]
  :pinned-paths #{\"docs/a.md\"} :pinned-hashes {\"docs/a.md\" \"sha256:...\"}}`.
  `inventories` maps `source_id` -> `{path bytes-or-string-or-sha256}`."
  [watch-entries inventories]
  (->> watch-entries
       (mapcat (fn [{:keys [source_id patterns pinned-paths pinned-hashes]}]
                 (let [inv (get inventories source_id {})
                       pinned-set (set (if (seq pinned-paths)
                                         pinned-paths
                                         (keys pinned-hashes)))]
                   (for [[path content] inv
                         pattern patterns
                         :when (glob-matches? pattern path)
                         :let [current-sha (entry-sha256 content)
                               pinned-sha (get pinned-hashes path)
                               change (cond
                                        (not (contains? pinned-set path)) :added
                                        (and (some? pinned-sha)
                                             (some? current-sha)
                                             (not= pinned-sha current-sha)) :modified
                                        :else nil)]
                         :when (some? change)]
                     (cond-> {:path path
                              :pattern pattern
                              :change change}
                       (some? source_id) (assoc :source_id source_id))))))
       (distinct)
       (sort-by (juxt #(or (:source_id %) "") :path :pattern))
       (vec)))

(defn- build-summary
  [items watch-gaps]
  (let [counts (frequencies (map :status items))]
    {:total (count items)
     :fresh (get counts :fresh 0)
     :ambient-update (get counts :ambient-update 0)
     :context-drift (get counts :context-drift 0)
     :quote-drift (get counts :quote-drift 0)
     :failed (count (filter :failed items))
     :rejected_alerts (count (filter :rejected_alert items))
     :watch_gaps (count watch-gaps)}))

(defn evaluate-drift
  "Evaluates a collection of citations against an optional `sources` catalog,
  an offline `:source-store` function, and optional `:watch` gap rules,
  returning a DriftReport map conforming to `:citena/DriftReport`."
  ([citations opts]
   (let [resolved-opts (resolve-drift-opts opts)
         sources-map (:sources opts)
         source-store (:source-store opts)
         items (mapv #(evaluate-citation % sources-map source-store resolved-opts)
                     citations)
         watch-gaps (if (:watch-gaps? resolved-opts)
                      (detect-watch-gaps (or (:watch opts) [])
                                         (or (:source-inventory opts) {}))
                      [])]
     {:schema_version 1
      :strict (:strict? resolved-opts)
      :summary (build-summary items watch-gaps)
      :results items
      :watch_gaps watch-gaps})))
