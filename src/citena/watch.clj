(ns citena.watch
  "Glob compilation, pattern validation, `watch.lock.yaml` merging, and
  pluggable pure offline `:watch` gap detection across `file_glob`, `vcs_refs`,
  `thread`, `json_collection`, and caller-registered `:watch-evaluators`."
  (:require
   [citena.hash :as hash]
   [citena.json-parser :as json-parser]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.set :as set]
   [clojure.string :as string]
   [clojure.walk :as walk]
   [medley.core :as medley])
  (:import
   (java.nio.file FileSystems Path PathMatcher)
   (java.util.regex PatternSyntaxException)))

(defn- normalize-glob-path
  ^Path [^String p]
  (.getPath (FileSystems/getDefault) (string/replace p "\\" "/") (into-array String [])))

(def ^:private max-glob-variants 32)

(defn- collapse-repeated-globstars
  [^String pattern]
  (-> pattern
      (string/replace #"^(\*\*/){2,}" "**/")
      (string/replace #"(/\*\*){2,}/" "/**/")))

(defn- globstar-indices
  "Scans `pattern` respecting backslash escapes and `[...]` character classes,
  returning `{:top-level [...] :brace-nested [...]}` start offsets of `**/`
  segments."
  [^String pattern]
  (let [len (.length pattern)]
    (loop [idx 0
           brace-depth 0
           in-class? false
           top []
           nested []]
      (if (< idx len)
        (let [ch (.charAt pattern idx)]
          (cond
            (and (= ch \\) (< (inc idx) len))
            (recur (+ idx 2) brace-depth in-class? top nested)

            in-class?
            (recur (inc idx) brace-depth (not= ch \]) top nested)

            (= ch \[)
            (recur (inc idx) brace-depth true top nested)

            (= ch \{)
            (recur (inc idx) (inc brace-depth) false top nested)

            (= ch \})
            (recur (inc idx) (max 0 (dec brace-depth)) false top nested)

            (and (zero? brace-depth)
                 (.startsWith pattern "**/" idx)
                 (or (zero? idx) (= \/ (.charAt pattern (dec idx)))))
            (recur (+ idx 3) brace-depth false (conj top idx) nested)

            (and (pos? brace-depth)
                 (.startsWith pattern "**/" idx)
                 (pos? idx)
                 (#{\/ \{ \,} (.charAt pattern (dec idx))))
            (recur (+ idx 3) brace-depth false top (conj nested idx))

            :else
            (recur (inc idx) brace-depth false top nested)))
        {:top-level top
         :brace-nested nested}))))

(defn- rewrite-top-level-globstars
  "Rewrites `**/` segments outside `{...}` brace groups into Java NIO `{**/,}`
  alternations so zero-or-more directories compile to a single `PathMatcher`."
  [^String pattern]
  (let [hits (:top-level (globstar-indices pattern))]
    (if (empty? hits)
      pattern
      (let [sb (StringBuilder. (+ (.length pattern) (* 4 (count hits))))]
        (loop [cursor (int 0)
               remaining hits]
          (if-let [idx (first remaining)]
            (let [i (int idx)]
              (.append sb pattern cursor i)
              (.append sb "{**/,}")
              (recur (int (+ i 3)) (rest remaining)))
            (do
              (.append sb pattern cursor (.length pattern))
              (.toString sb))))))))

(defn- single-step-brace-nested-globstars
  "Emits single-step variants dropping each `**/` segment strictly inside a
  `{...}` brace group (`brace-depth > 0`), ignoring backslash escapes, `[...]`
  character classes, and top-level (`brace-depth == 0`) `**/` segments."
  [^String cur]
  (mapv (fn [idx] (str (subs cur 0 idx) (subs cur (+ idx 3))))
        (:brace-nested (globstar-indices cur))))

(defn- expand-brace-nested-globstars
  [^String pattern]
  (loop [pending [pattern]
         seen #{pattern}]
    (if (or (empty? pending) (>= (count seen) max-glob-variants))
      (vec seen)
      (let [cur (first pending)
            budget (- max-glob-variants (count seen))
            fresh (take budget (remove seen (single-step-brace-nested-globstars cur)))]
        (recur (into (subvec pending 1) fresh)
               (into seen fresh))))))

(defn- compile-glob-matchers
  [^String pattern]
  (let [fs (FileSystems/getDefault)
        collapsed (collapse-repeated-globstars pattern)
        expanded (expand-brace-nested-globstars collapsed)
        variants (mapv rewrite-top-level-globstars expanded)]
    (mapv #(.getPathMatcher fs (str "glob:" %)) variants)))

(defn validate-glob-pattern
  "Validates a watch glob `pattern` against Java NIO `PathMatcher` syntax,
  returning `{:ok true :value pattern}` or a structured `:watch/invalid-glob`
  error on malformed glob syntax."
  [pattern]
  (if-not (and (string? pattern) (pos? (count pattern)))
    (result/err :watch/invalid-glob "Watch glob pattern must be a non-empty string")
    (try
      (compile-glob-matchers pattern)
      (result/ok pattern)
      (catch PatternSyntaxException ex
        (result/err :watch/invalid-glob
                    (str "Invalid watch glob pattern " (pr-str pattern) ": " (.getMessage ex)))))))

(defn- compile-glob
  [^String pattern]
  (try
    (let [matchers (compile-glob-matchers pattern)]
      (fn [^Path normalized-path]
        (boolean (some #(.matches ^PathMatcher % normalized-path) matchers))))
    (catch PatternSyntaxException _
      (constantly false))))

(defn- entry-sha256
  [v]
  (cond
    (and (string? v) (re-matches #"^sha256:[0-9a-f]{64}$" v)) v
    (bytes? v) (hash/sha256-bytes v)
    (string? v) (hash/sha256-string v)
    :else nil))

(defn- normalize-kind
  [entry]
  (let [k (:kind entry)]
    (cond
      (keyword? k) k
      (and (string? k) (pos? (count k))) (keyword k)
      :else :file_glob)))

(defn- extract-locks-map
  [watch-lock]
  (cond
    (nil? watch-lock) nil
    (map? (:locks watch-lock)) (:locks watch-lock)
    (map? (get watch-lock "locks")) (get watch-lock "locks")
    (and (map? watch-lock) (not (contains? watch-lock :schema_version))) watch-lock
    :else nil))

(defn- merge-entry-with-lock
  [entry lock]
  (if-not (map? lock)
    entry
    (case (normalize-kind entry)
      :file_glob
      (cond-> entry
        (contains? lock :pinned_paths) (assoc :pinned_paths (:pinned_paths lock))
        (seq (:pinned_hashes lock)) (update :pinned_hashes #(merge (or % {}) (:pinned_hashes lock))))

      :vcs_refs
      (cond-> entry
        (seq (:pinned_refs lock)) (update :pinned_refs #(merge (or % {}) (:pinned_refs lock))))

      :thread
      (cond-> entry
        (map? (:watermark lock)) (update :watermark #(merge (or % {}) (:watermark lock))))

      :json_collection
      (cond-> entry
        (contains? lock :pinned_keys) (assoc :pinned_keys (:pinned_keys lock))
        (seq (:pinned_hashes lock)) (update :pinned_hashes #(merge (or % {}) (:pinned_hashes lock))))

      (cond-> entry
        (map? (:pinned lock)) (update :pinned #(merge (or % {}) (:pinned lock)))))))

(defn merge-watch-lock
  "Deterministically merges machine-updated cursors and watermarks from
  `watch-lock` (a `:citena/WatchLockDocument` or `{id-or-source-id lock-entry}`
  map) over authored `watch-entries`. Each entry matches `locks` by `:id` first,
  falling back to `:source_id`."
  [watch-entries watch-lock]
  (let [locks (extract-locks-map watch-lock)]
    (if (empty? locks)
      (vec watch-entries)
      (mapv (fn [entry]
              (let [lock (or (when-let [wid (:id entry)] (get locks wid))
                             (when-let [sid (:source_id entry)] (get locks sid)))]
                (merge-entry-with-lock entry lock)))
            watch-entries))))

(defn- stringify-keys-deep
  [x]
  (walk/postwalk
   (fn [node]
     (if (map? node)
       (update-keys node #(if (keyword? %) (name %) (str %)))
       node))
   x))

(defn- keywordize-keys-deep
  [x]
  (walk/postwalk
   (fn [node]
     (if (map? node)
       (update-keys node #(if (string? %) (keyword %) %))
       node))
   x))

(defn- parse-structured-input
  "Parses raw offline snapshot content (map/vector, UTF-8 string, or byte array)
  as JSON (falling back to YAML 1.2), returning a data structure with string
  keys or nil when unavailable/invalid."
  [raw]
  (cond
    (nil? raw) nil
    (or (map? raw) (vector? raw) (sequential? raw)) (stringify-keys-deep raw)
    (bytes? raw) (let [decoded (utf8/decode-strict raw)]
                   (when (result/ok? decoded)
                     (parse-structured-input (:value decoded))))
    (string? raw) (let [j-res (json-parser/parse-json-strict raw)]
                    (if (result/ok? j-res)
                      (:value j-res)
                      (let [y-res (yaml/parse-string raw {:key-fn identity})]
                        (when (result/ok? y-res)
                          (stringify-keys-deep (:value y-res))))))
    :else nil))

(defn- resolve-watch-input
  "Resolves offline observed data for non-`file_glob` watch entries strictly
  from caller-injected `:watch-observations`, `:inventories`, or `:source-store`."
  [entry {:keys [inventories watch-observations source-store sources]}]
  (let [wid (:id entry)
        sid (:source_id entry)]
    (cond
      (and (some? wid) (map? watch-observations) (contains? watch-observations wid))
      (get watch-observations wid)

      (and (some? sid) (map? watch-observations) (contains? watch-observations sid))
      (get watch-observations sid)

      (some? sid)
      (let [src-entry (when (map? sources) (get sources sid))
            target-path (or (:path entry)
                            (get-in src-entry [:snapshot :path])
                            (:path src-entry)
                            (get-in src-entry [:witness :path]))
            inv-for-src (when (map? inventories) (get inventories sid))]
        (cond
          (and (some? target-path) (map? inv-for-src) (contains? inv-for-src target-path))
          (get inv-for-src target-path)

          (and (some? target-path) (ifn? source-store))
          (source-store {:source-id sid :path target-path :overlay src-entry})

          (and (map? inv-for-src) (= 1 (count inv-for-src))
               (let [v (val (first inv-for-src))]
                 (or (bytes? v) (and (string? v)
                                     (or (string/starts-with? (string/triml v) "{")
                                         (string/starts-with? (string/triml v) "[")
                                         (string/includes? v "\n"))))))
          (val (first inv-for-src))

          (some? inv-for-src)
          inv-for-src

          :else nil))

      :else nil)))

(defn- evaluate-file-glob
  [entry {:keys [inventories]}]
  (let [source-id (:source_id entry)
        patterns (:patterns entry)
        pinned-paths (or (:pinned_paths entry) (:pinned-paths entry))
        pinned-hashes (or (:pinned_hashes entry) (:pinned-hashes entry))
        inv (get inventories source-id {})
        pinned-set (set (if (seq pinned-paths)
                          pinned-paths
                          (keys pinned-hashes)))
        compiled (mapv (fn [pat] [pat (compile-glob pat)]) patterns)]
    (for [[path content] inv
          :let [norm-path (normalize-glob-path path)]
          [pattern matcher] compiled
          :when (matcher norm-path)
          :let [current-sha (entry-sha256 content)
                pinned-sha (get pinned-hashes path)
                change (cond
                         (not (contains? pinned-set path)) :added
                         (and (some? pinned-sha)
                              (some? current-sha)
                              (not= pinned-sha current-sha)) :modified
                         :else nil)]
          :when (some? change)]
      (medley/assoc-some {:path path
                          :pattern pattern
                          :change change}
                         :watch_id (:id entry)
                         :kind (:kind entry)
                         :source_id source-id))))

(defn- normalize-vcs-refs-observation
  [raw]
  (when-let [parsed (parse-structured-input raw)]
    (when (map? parsed)
      (if (map? (get parsed "refs"))
        {:refs (into {}
                     (keep (fn [[k v]]
                             (when (and (some? k) (string? v))
                               [(str k) v])))
                     (get parsed "refs"))
         :ancestry (or (get parsed "ancestry")
                       (get parsed "ancestry_map")
                       {})}
        {:refs (into {}
                     (keep (fn [[k v]]
                             (when (and (some? k) (string? v))
                               [(str k) v])))
                     parsed)
         :ancestry {}}))))

(defn- classify-ref-ancestry
  [ancestry ref-name old-rev new-rev]
  (let [by-ref (when (map? ancestry) (get ancestry ref-name))
        by-ref-kw (when (or (keyword? by-ref) (string? by-ref))
                    (keyword by-ref))
        by-rev (when (map? ancestry) (get ancestry new-rev))]
    (cond
      (= :fast_forward by-ref-kw) [:fast_forward :fast_forward]
      (= :non_fast_forward by-ref-kw) [:non_fast_forward :non_fast_forward]
      (or (set? by-rev) (sequential? by-rev))
      (if (contains? (set by-rev) old-rev)
        [:fast_forward :fast_forward]
        [:non_fast_forward :non_fast_forward])
      :else [:non_fast_forward :unknown])))

(defn- evaluate-vcs-refs
  [entry ctx]
  (when-let [{:keys [refs ancestry]} (normalize-vcs-refs-observation (resolve-watch-input entry ctx))]
    (let [pinned-refs (into {}
                            (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) v]))
                            (or (:pinned_refs entry) (:pinned-refs entry) {}))
          patterns (:patterns entry)
          compiled (when (seq patterns)
                     (mapv (fn [pat] [pat (compile-glob pat)]) patterns))
          all-refs (sort (into (set (keys pinned-refs)) (keys refs)))]
      (for [ref-name all-refs
            :let [matched-pattern (if compiled
                                    (some (fn [[pat matcher]]
                                            (when (matcher (normalize-glob-path ref-name))
                                              pat))
                                          compiled)
                                    ::all)]
            :when (some? matched-pattern)
            :let [in-pinned? (contains? pinned-refs ref-name)
                  in-obs? (contains? refs ref-name)
                  pin-rev (get pinned-refs ref-name)
                  obs-rev (get refs ref-name)]
            :when (or (not in-pinned?) (not in-obs?) (not= pin-rev obs-rev))
            :let [[change ancestry-status]
                  (cond
                    (not in-pinned?) [:added nil]
                    (not in-obs?) [:deleted nil]
                    :else (classify-ref-ancestry ancestry ref-name pin-rev obs-rev))]]
        (medley/assoc-some {:kind :vcs_refs
                            :ref ref-name
                            :change change}
                           :watch_id (:id entry)
                           :source_id (:source_id entry)
                           :pattern (when (string? matched-pattern) matched-pattern)
                           :pinned_rev pin-rev
                           :observed_rev obs-rev
                           :ancestry_status ancestry-status)))))

(defn- count-added-comments
  [watermark obs-comments]
  (let [obs-count (count obs-comments)
        obs-last-id (when (seq obs-comments) (:id (peek obs-comments)))]
    (cond
      (contains? watermark :last_comment_id)
      (let [pin-id (:last_comment_id watermark)]
        (if (nil? pin-id)
          obs-count
          (let [found-idx (first (keep-indexed (fn [idx c]
                                                 (when (= pin-id (:id c)) idx))
                                               obs-comments))]
            (cond
              (some? found-idx) (- obs-count (inc found-idx))
              (and (contains? watermark :comment_count)
                   (> obs-count (:comment_count watermark)))
              (- obs-count (:comment_count watermark))
              (and (pos? obs-count) (not= pin-id obs-last-id)) obs-count
              :else 0))))

      (contains? watermark :comment_count)
      (max 0 (- obs-count (:comment_count watermark)))

      :else 0)))

(defn- evaluate-thread
  [entry ctx]
  (when-let [parsed (parse-structured-input (resolve-watch-input entry ctx))]
    (when (map? parsed)
      (let [observed (keywordize-keys-deep parsed)
            raw-wm (:watermark entry)
            watermark (if (seq raw-wm)
                        raw-wm
                        {:state nil :labels [] :comment_count 0})
            common (medley/assoc-some {:kind :thread}
                                      :watch_id (:id entry)
                                      :source_id (:source_id entry)
                                      :path (:path entry))
            state-diffs (reduce (fn [acc k]
                                  (if (and (contains? watermark k)
                                           (not= (get watermark k) (get observed k)))
                                    (-> acc
                                        (assoc-in [:pinned k] (get watermark k))
                                        (assoc-in [:observed k] (get observed k)))
                                    acc))
                                {}
                                [:state :draft :merged_at])
            state-gap (when (seq state-diffs)
                        (assoc common
                               :change :state_changed
                               :details state-diffs))
            labels-gap (when (contains? watermark :labels)
                         (let [pin-set (set (or (:labels watermark) []))
                               obs-set (set (or (:labels observed) []))]
                           (when (not= pin-set obs-set)
                             (assoc common
                                    :change :labels_changed
                                    :details {:added (vec (sort (set/difference obs-set pin-set)))
                                              :removed (vec (sort (set/difference pin-set obs-set)))}))))
            obs-comments (vec (or (:comments observed) []))
            obs-count (count obs-comments)
            obs-last-id (when (seq obs-comments) (:id (peek obs-comments)))
            added-count (count-added-comments watermark obs-comments)
            comments-gap (when (pos? added-count)
                           (assoc common
                                  :change :comments_added
                                  :details (medley/assoc-some
                                            {:added_count added-count
                                             :observed_comment_count obs-count}
                                            :pinned_comment_count (:comment_count watermark)
                                            :pinned_last_comment_id (:last_comment_id watermark)
                                            :observed_last_comment_id obs-last-id)))]
        (into [] (remove nil?) [state-gap labels-gap comments-gap])))))

(defn- evaluate-json-collection
  [entry ctx]
  (when-let [parsed (parse-structured-input (resolve-watch-input entry ctx))]
    (let [pointer (or (:pointer entry) "")
          key-field (:key_field entry)
          ptr-res (json-parser/parse-json-pointer pointer)
          sel-res (when (result/ok? ptr-res)
                    (json-parser/resolve-json-pointer parsed (:value ptr-res)))]
      (when (and (some? sel-res)
                 (result/ok? sel-res)
                 (sequential? (:value sel-res)))
        (let [items (:value sel-res)
              observed-map (reduce (fn [acc item]
                                     (if (and (map? item) (some? (get item key-field)))
                                       (let [k (str (get item key-field))
                                             sha (hash/sha256-string (hash/canonical-json item))]
                                         (assoc acc k sha))
                                       acc))
                                   {}
                                   items)
              pinned-keys (or (:pinned_keys entry) (:pinned-keys entry))
              pinned-hashes (into {}
                                  (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) v]))
                                  (or (:pinned_hashes entry) (:pinned-hashes entry) {}))
              pinned-set (set (if (seq pinned-keys)
                                pinned-keys
                                (keys pinned-hashes)))
              all-keys (sort (into pinned-set (keys observed-map)))]
          (for [k all-keys
                :let [in-pinned? (contains? pinned-set k)
                      in-obs? (contains? observed-map k)
                      pin-sha (get pinned-hashes k)
                      obs-sha (get observed-map k)
                      change (cond
                               (not in-pinned?) :added
                               (not in-obs?) :removed
                               (and (some? pin-sha) (not= pin-sha obs-sha)) :modified
                               :else nil)]
                :when (some? change)]
            (medley/assoc-some {:kind :json_collection
                                :pointer pointer
                                :key k
                                :change change}
                               :watch_id (:id entry)
                               :source_id (:source_id entry)
                               :path (:path entry)
                               :pinned_sha256 pin-sha
                               :observed_sha256 obs-sha)))))))

(def built-in-evaluators
  "Built-in pure offline watch evaluators keyed by watch kind keyword."
  {:file_glob evaluate-file-glob
   :vcs_refs evaluate-vcs-refs
   :thread evaluate-thread
   :json_collection evaluate-json-collection})

(defn- resolve-evaluator
  [kind custom-evaluators]
  (or (when (map? custom-evaluators)
        (or (get custom-evaluators kind)
            (get custom-evaluators (name kind))))
      (get built-in-evaluators kind)))

(defn- normalize-custom-gap
  [entry kind gap]
  (when (map? gap)
    (cond-> gap
      (not (contains? gap :kind)) (assoc :kind kind)
      (and (not (contains? gap :source_id)) (some? (:source_id entry)))
      (assoc :source_id (:source_id entry))
      (and (not (contains? gap :watch_id)) (some? (:id entry)))
      (assoc :watch_id (:id entry))
      (and (not (contains? gap :path)) (some? (:path entry)))
      (assoc :path (:path entry)))))

(defn- gap-sort-key
  [gap]
  [(or (:source_id gap) "")
   (or (:watch_id gap) "")
   (name (or (:kind gap) :file_glob))
   (or (:path gap) "")
   (or (:ref gap) (:key gap) "")
   (or (:pattern gap) (:pointer gap) "")
   (let [ch (:change gap)]
     (cond
       (keyword? ch) (name ch)
       (some? ch) (str ch)
       :else ""))])

(defn detect-watch-gaps
  "Evaluates declared `:watch` rules offline against `inventories` and optional
  structured snapshots / `:watch-observations` / `:watch-evaluators`.

  Built-in watch kinds (dispatching on `:kind`, defaulting to `:file_glob`):
  - `:file_glob` — single-tree file inventory glob matching (`:added`, `:modified`).
  - `:vcs_refs` — pinned vs. observed `{ref -> rev}` map with optional ref globs
    and ancestry map (`:added`, `:deleted`, `:fast_forward`, `:non_fast_forward`).
  - `:thread` — pinned watermark vs. observed `:citena/ThreadSnapshot`
    (`:state_changed`, `:labels_changed`, `:comments_added`).
  - `:json_collection` — keyed-array diff over canonical JSON snapshots
    (`:added`, `:modified`, `:removed`).
  - Custom kinds — resolved via `:watch-evaluators` `{kind-kw (fn [entry ctx])}`.

  Optional `opts` keys: `:watch-evaluators`, `:watch-observations`,
  `:source-store`, `:sources`, `:watch-lock`."
  ([watch-entries inventories]
   (detect-watch-gaps watch-entries inventories {}))
  ([watch-entries inventories opts]
   (let [merged-entries (if-let [wl (:watch-lock opts)]
                          (merge-watch-lock watch-entries wl)
                          watch-entries)
         ctx {:inventories (or inventories {})
              :watch-observations (:watch-observations opts)
              :source-store (:source-store opts)
              :sources (:sources opts)}
         custom-evals (:watch-evaluators opts)]
     (->> merged-entries
          (mapcat (fn [entry]
                    (let [kind (normalize-kind entry)
                          eval-fn (resolve-evaluator kind custom-evals)]
                      (when (ifn? eval-fn)
                        (let [raw-gaps (eval-fn entry ctx)]
                          (if (contains? built-in-evaluators kind)
                            raw-gaps
                            (keep #(normalize-custom-gap entry kind %) raw-gaps)))))))
          (distinct)
          (sort-by gap-sort-key)
          (vec)))))
