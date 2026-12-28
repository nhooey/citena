(ns citena.watch
  "Glob compilation, pattern validation, and source-inventory `:watch` gap
  detection for untriaged upstream additions and modifications."
  (:require
   [citena.hash :as hash]
   [citena.result :as result]
   [clojure.string :as string]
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

(defn detect-watch-gaps
  "Compares upstream file inventories against declared `:watch` rules to surface
  untriaged `:added` and `:modified` files not yet pinned.

  Each watch entry is `{:source_id ... :patterns [\"docs/**/*.md\"]
  :pinned_paths [\"docs/a.md\"] :pinned_hashes {\"docs/a.md\" \"sha256:...\"}}`
  (also accepting Clojure-idiomatic `:pinned-paths` and `:pinned-hashes` keys).
  `inventories` maps `source_id` -> `{path bytes-or-string-or-sha256}`."
  [watch-entries inventories]
  (->> watch-entries
       (mapcat (fn [entry]
                 (let [source_id (:source_id entry)
                       patterns (:patterns entry)
                       pinned-paths (or (:pinned_paths entry) (:pinned-paths entry))
                       pinned-hashes (or (:pinned_hashes entry) (:pinned-hashes entry))
                       inv (get inventories source_id {})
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
                                        :source_id source_id)))))
       (distinct)
       (sort-by (juxt #(or (:source_id %) "") :path :pattern))
       (vec)))
