(ns citena.privacy
  "Universal witness-redaction policy applied across provenance, rationale,
  pairs, drift diffs, and verify JSON artifacts.

  Default flags and placeholders come from `resources/citena/defaults.yaml`."
  (:require
   [citena.defaults :as defaults]
   [citena.provider :as provider]
   [citena.result :as result]
   [clojure.string :as string]))

(def ^:private path-fields
  [:path "path"])

(def ^:private excerpt-fields
  [:exact "exact"
   :prefix "prefix"
   :suffix "suffix"
   :start "start"
   :end "end"
   :quote "quote"
   :excerpt "excerpt"
   :diff "diff"
   :expected "expected"
   :actual "actual"])

(def ^:private excerpt-collection-fields
  [:lines "lines"
   :hunks "hunks"])

(def ^:private local-file-kinds
  #{:local_file "local_file"})

(def ^:private private-visibilities
  #{:private "private" :copyrighted "copyrighted"})

(def ^:private drift-diff-keys
  #{:expected :actual :diff :lines :redacted
    "expected" "actual" "diff" "lines" "redacted"})

(def ^:private diff-field-keys
  #{:diff "diff"})

(defn- safe-contains?
  [m k]
  (try
    (contains? m k)
    (catch ClassCastException _
      false)))

(defn- safe-get
  [m k]
  (try
    (get m k)
    (catch ClassCastException _
      nil)))

(defn- fetch
  [m k]
  (or (safe-get m k) (safe-get m (name k))))

(defn show-private?
  "Resolves `:show-private` from `opts`, falling back to `privacy.show_private`
  in shipped defaults."
  [opts]
  (true? (if (contains? opts :show-private)
           (:show-private opts)
           (:show_private (defaults/section :privacy)))))

(defn witness-summary
  "Extracts the canonical redaction-relevant summary keys from witness map `witness`."
  [witness]
  (when (map? witness)
    (let [base (select-keys witness [:witness_id :kind :provider :presentation_url
                                     :path :visibility :private :copyrighted])
          tier (get-in witness [:attestation :tier])]
      (if (some? tier)
        (assoc base :attestation_tier tier)
        base))))

(defn collect-witnesses
  "Merges witnesses declared on `sources` entries with top-level `top-witnesses`,
  preferring explicit top-level entries on `:witness_id` collision."
  [sources top-witnesses]
  (let [from-sources (into {}
                           (keep (fn [[_ entry]]
                                   (when-let [w (:witness entry)]
                                     [(:witness_id w) w])))
                           sources)]
    (merge from-sources top-witnesses)))

(defn attach-source-witness
  "Attaches the matching source entry's `:witness` onto `citation` when
  `citation` is a map without `:witness`."
  [citation sources]
  (if (and (map? citation) (nil? (:witness citation)))
    (if-let [w (get-in sources [(:source_id citation) :witness])]
      (assoc citation :witness w)
      citation)
    citation))

(defn- resolve-providers-for-privacy
  [opts]
  (if (or (seq (:providers opts))
          (seq (:user-providers opts))
          (seq (:project-providers opts)))
    (let [res (provider/resolve-providers (select-keys opts [:providers :user-providers :project-providers]))]
      (if (result/ok? res)
        (:value res)
        (provider/shipped-provider-descriptors)))
    (provider/shipped-provider-descriptors)))

(defn- redact-opts
  [opts]
  (let [privacy-cfg (defaults/section :privacy)]
    {:show-private (show-private? opts)
     :path-placeholder (or (:redacted-path-placeholder opts)
                           (:redacted_path_placeholder privacy-cfg))
     :excerpt-placeholder (or (:redacted-excerpt-placeholder opts)
                              (:redacted_excerpt_placeholder privacy-cfg))
     :providers (resolve-providers-for-privacy opts)}))

(defn- local-file-witness?
  [m]
  (and (map? m)
       (contains? local-file-kinds (fetch m :kind))))

(defn- snapshot-witness?
  [m providers]
  (and (map? m)
       (boolean (provider/snapshot-backed? m providers))))

(defn private-witness?
  "Returns true when witness or entry `m` references a `local_file` or marks
  itself as private or copyrighted."
  [m]
  (and (map? m)
       (or (local-file-witness? m)
           (true? (fetch m :private))
           (true? (fetch m :copyrighted))
           (contains? private-visibilities (fetch m :visibility)))))

(defn- effective-context
  [m providers parent-private? parent-redact-path?]
  (let [nested-witness (when (map? m) (fetch m :witness))
        local? (boolean (or (local-file-witness? m)
                            (local-file-witness? nested-witness)))
        private? (boolean (or parent-private?
                              local?
                              (private-witness? m)
                              (private-witness? nested-witness)))
        snapshot? (boolean (or (snapshot-witness? m providers)
                               (snapshot-witness? nested-witness providers)))
        redact-path? (boolean (or parent-redact-path?
                                  local?
                                  (and private? snapshot?)))]
    {:private? private?
     :redact-path? redact-path?}))

(defn- structured-drift-diff?
  [k v]
  (and (contains? diff-field-keys k)
       (map? v)
       (every? #(contains? drift-diff-keys %) (keys v))))

(defn- replace-present-keys
  [m ks replacement]
  (reduce (fn [acc k]
            (let [v (safe-get acc k)]
              (if (and (safe-contains? acc k)
                       (some? v)
                       (not (structured-drift-diff? k v)))
                (assoc acc k replacement)
                acc)))
          m
          ks))

(defn- mark-redacted
  [m]
  (let [redacted-key (if (some string? (keys m)) "redacted" :redacted)]
    (assoc m redacted-key true)))

(def ^:private private-url-fields
  [:presentation_url "presentation_url"
   :thread_uri "thread_uri"
   :url "url"
   :version_url "version_url"
   :run_url "run_url"])

(defn- redact-map-fields
  [m redact-path? path-placeholder excerpt-placeholder force-mark?]
  (let [updated (-> m
                    (cond-> redact-path? (replace-present-keys path-fields path-placeholder))
                    (replace-present-keys private-url-fields path-placeholder)
                    (replace-present-keys excerpt-fields excerpt-placeholder)
                    (replace-present-keys excerpt-collection-fields [excerpt-placeholder]))]
    (if (or force-mark? (not= updated m))
      (mark-redacted updated)
      updated)))

(defn- redact-tree
  [node opts parent-private? parent-redact-path? root-mark?]
  (let [{:keys [path-placeholder excerpt-placeholder providers]} opts]
    (cond
      (map? node)
      (let [{:keys [private? redact-path?]} (effective-context node providers parent-private? parent-redact-path?)
            redacted-here (if private?
                            (redact-map-fields node redact-path? path-placeholder excerpt-placeholder root-mark?)
                            node)]
        (if (sorted? redacted-here)
          (reduce-kv (fn [acc k v]
                       (assoc acc k (redact-tree v opts private? redact-path? false)))
                     (empty redacted-here)
                     redacted-here)
          (update-vals redacted-here #(redact-tree % opts private? redact-path? false))))

      (vector? node)
      (mapv #(redact-tree % opts parent-private? parent-redact-path? false) node)

      (sequential? node)
      (mapv #(redact-tree % opts parent-private? parent-redact-path? false) node)

      (set? node)
      (into #{} (map #(redact-tree % opts parent-private? parent-redact-path? false)) node)

      :else node)))

(defn redact-witness
  "Redacts private `local_file` paths and verbatim copyrighted excerpts from a
  witness, source entry, or citation map (including nested `:witness` wrappers
  and descendant maps) unless `:show-private true` is set."
  ([witness]
   (redact-witness witness {}))
  ([witness opts]
   (let [{:keys [show-private providers] :as resolved} (redact-opts opts)]
     (if (or show-private (not (map? witness)))
       witness
       (let [{:keys [private?]} (effective-context witness providers false false)]
         (if-not private?
           witness
           (redact-tree witness resolved false false true)))))))

(defn redact-diff
  "Redacts expected/actual excerpts, diff text, hunks, lines, descendant maps,
  and private `local_file` paths from a drift diff entry unless
  `:show-private true` is set."
  ([diff-entry]
   (redact-diff diff-entry {}))
  ([diff-entry opts]
   (redact-witness diff-entry opts)))

(defn redact-provenance
  "Recursively redacts private witnesses, wrappers, diffs, and all descendant
  maps beneath them across a provenance, rationale, pairs, or verify data
  structure unless `:show-private true` is set."
  ([data]
   (redact-provenance data {}))
  ([data opts]
   (let [{:keys [show-private] :as resolved} (redact-opts opts)]
     (if show-private
       data
       (redact-tree data resolved false false false)))))

(def free-text-scrub-keys
  "Free-text map keys scrubbed of private witness paths when redacting outputs."
  #{:text :notes :option :title :description :message :claim :summary
    "text" "notes" "option" "title" "description" "message" "claim" "summary"})

(defn scrub-string
  "Replaces every collected private path in `paths` inside string `text` with
  `placeholder`."
  [^String text paths placeholder]
  (if (or (empty? paths) (not (string? text)) (string/blank? text))
    text
    (reduce (fn [acc p] (string/replace acc p placeholder)) text paths)))

(defn scrub-private-strings
  "Replaces every collected private path in `paths` inside free-text string
  fields (`free-text-scrub-keys`) throughout `data` with `placeholder`."
  [data paths placeholder]
  (if (empty? paths)
    data
    (let [scrub (fn scrub [x]
                  (cond
                    (map? x)
                    (reduce-kv (fn [acc k v]
                                 (assoc acc k (if (and (string? v) (contains? free-text-scrub-keys k))
                                                (scrub-string v paths placeholder)
                                                (scrub v))))
                               (empty x)
                               x)

                    (vector? x) (mapv scrub x)
                    (sequential? x) (mapv scrub x)
                    :else x))]
      (scrub data))))

(defn collect-private-paths
  "Collects all distinct non-empty string `:path` values across private
  `sources`, `witnesses`, and citation/nested-witness maps in `records` without
  short-circuiting overridden paths, ordered longest-first for safe scrubbing."
  [sources witnesses records]
  (let [entry-paths (fn [m]
                      (when (map? m)
                        (remove nil? [(fetch m :path)
                                      (when-let [w (fetch m :witness)]
                                        (when (map? w) (fetch w :path)))])))
        from-sources (mapcat (fn [[_ entry]]
                               (when (or (private-witness? entry)
                                         (private-witness? (fetch entry :witness)))
                                 (entry-paths entry)))
                             sources)
        from-witnesses (keep (fn [[_ w]]
                               (when (private-witness? w)
                                 (fetch w :path)))
                             witnesses)
        from-cits (mapcat (fn [rec]
                            (mapcat (fn [c]
                                      (let [src (get sources (fetch c :source_id))
                                            w (fetch c :witness)
                                            sw (when (map? src) (fetch src :witness))]
                                        (when (or (private-witness? c)
                                                  (private-witness? src)
                                                  (private-witness? w)
                                                  (private-witness? sw))
                                          (concat (entry-paths c)
                                                  (entry-paths src)))))
                                    (:citations rec)))
                          records)]
    (->> (concat from-sources from-witnesses from-cits)
         (filter #(and (string? %) (pos? (count %))))
         distinct
         (sort-by (fn [p] [(- (count p)) p]))
         vec)))
