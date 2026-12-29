(ns citena.yaml
  "Strict YAML 1.2 Core Schema loader backed by `org.snakeyaml/snakeyaml-engine`.

  Preserves ISO-8601 dates/timestamps and YAML 1.1 booleans (`on`, `off`, `yes`,
  `no`) as strings, decodes sequences to Clojure vectors and mappings to plain
  Clojure maps, rejects duplicate keys, and disables anchors, aliases, and merge
  keys by default."
  (:require
   [citena.result :as result])
  (:import
   (java.util ArrayList Collection LinkedHashMap List Map Optional Set)
   (org.snakeyaml.engine.v2.api Dump DumpSettings LoadSettings)
   (org.snakeyaml.engine.v2.common FlowStyle)
   (org.snakeyaml.engine.v2.composer Composer)
   (org.snakeyaml.engine.v2.constructor StandardConstructor)
   (org.snakeyaml.engine.v2.events Event Event$ID NodeEvent ScalarEvent)
   (org.snakeyaml.engine.v2.exceptions DuplicateKeyException Mark YamlEngineException)
   (org.snakeyaml.engine.v2.parser Parser ParserImpl)
   (org.snakeyaml.engine.v2.scanner Scanner ScannerImpl StreamReader)
   (org.snakeyaml.engine.v2.schema CoreSchema)))

(def ^:private merge-tag "tag:yaml.org,2002:merge")

(defn- mark->span
  [^Mark mark]
  (when mark
    {:line (inc (.getLine mark))
     :column (inc (.getColumn mark))
     :index (.getIndex mark)}))

(defn- event->span
  [^Event event]
  (when event
    (let [^Optional opt (.getStartMark event)]
      (when (.isPresent opt)
        (mark->span ^Mark (.get opt))))))

;; Security bootstrap defaults mirror `resources/citena/defaults.yaml`
;; because `citena.defaults` depends on `citena.yaml`.
;; `citena.yaml-test` enforces parity between these constants and the YAML file.
(def bootstrap-defaults
  "Default YAML loader security settings mirroring `resources/citena/defaults.yaml`."
  {:allow-duplicate-keys? false
   :max-aliases 0
   :max-code-points 3145728})

(defn- build-settings
  ^LoadSettings [{:keys [allow-duplicate-keys? max-aliases max-code-points]
                  :or {allow-duplicate-keys? (:allow-duplicate-keys? bootstrap-defaults)
                       max-aliases (:max-aliases bootstrap-defaults)
                       max-code-points (:max-code-points bootstrap-defaults)}}]
  (-> (LoadSettings/builder)
      (.setSchema (CoreSchema.))
      (.setAllowDuplicateKeys (boolean allow-duplicate-keys?))
      (.setMaxAliasesForCollections (int max-aliases))
      (.setCodePointLimit (int max-code-points))
      (.build)))

(defn- merge-scalar-key?
  [^ScalarEvent event]
  (let [tag (.getTag event)
        implicit (.getImplicit event)]
    (or (and (.isPresent tag) (= merge-tag (.get tag)))
        (and (= "<<" (.getValue event))
             (.canOmitTagInPlainScalar implicit)))))

(defn- inspect-event
  "Advances `[stack errors]` for a single YAML `Event`, recording any
  disallowed anchor, alias, or merge-key errors with source spans."
  [[stack errors] ^Event event {:keys [allow-anchors? allow-aliases? allow-merge-keys?]}]
  (let [id (.getEventId event)
        span (event->span event)
        in-mapping-key? (when-let [top (peek stack)]
                          (and (= :mapping (:kind top))
                               (even? (:count top))))
        anchor-err (when (and (not allow-anchors?)
                              (instance? NodeEvent event)
                              (.isPresent (.getAnchor ^NodeEvent event)))
                     (result/error :yaml/anchor-forbidden
                                   "YAML anchors are disabled"
                                   []
                                   span))
        alias-err (when (and (not allow-aliases?)
                             (= id Event$ID/Alias))
                    (result/error :yaml/alias-forbidden
                                  "YAML aliases are disabled"
                                  []
                                  span))
        merge-err (when (and (not allow-merge-keys?)
                             in-mapping-key?
                             (instance? ScalarEvent event)
                             (merge-scalar-key? event))
                    (result/error :yaml/merge-key-forbidden
                                  "YAML merge keys are disabled"
                                  []
                                  span))
        next-stack (cond
                     (= id Event$ID/MappingStart)
                     (conj (if (seq stack)
                             (update-in stack [(dec (count stack)) :count] inc)
                             stack)
                           {:kind :mapping :count 0})

                     (= id Event$ID/SequenceStart)
                     (conj (if (seq stack)
                             (update-in stack [(dec (count stack)) :count] inc)
                             stack)
                           {:kind :sequence :count 0})

                     (#{Event$ID/MappingEnd Event$ID/SequenceEnd} id)
                     (if (seq stack) (pop stack) stack)

                     (and (seq stack)
                          (#{Event$ID/Scalar Event$ID/Alias} id))
                     (update-in stack [(dec (count stack)) :count] inc)

                     :else
                     stack)
        next-errors (cond-> errors
                      anchor-err (conj anchor-err)
                      alias-err (conj alias-err)
                      merge-err (conj merge-err))]
    [next-stack next-errors]))

(defn- auditing-parser
  "Wraps a SnakeYAML Engine `Parser` to enforce anchor, alias, and merge-key
  restrictions in the same single pass that `Composer` consumes events."
  ^Parser [^Parser delegate state-ref opts]
  (reify Parser
    (checkEvent [_ choice]
      (.checkEvent delegate choice))
    (peekEvent [_]
      (.peekEvent delegate))
    (next [_]
      (let [event (.next delegate)]
        (vswap! state-ref inspect-event event opts)
        event))
    (hasNext [_]
      (.hasNext delegate))))

(defn- normalize-value
  [v key-fn]
  (cond
    (instance? Map v)
    (persistent!
     (reduce (fn [acc [k entry-v]]
               (let [nk (if (string? k) (key-fn k) k)]
                 (assoc! acc nk (normalize-value entry-v key-fn))))
             (transient {})
             v))

    (instance? List v)
    (mapv #(normalize-value % key-fn) v)

    (instance? Set v)
    (into #{} (map #(normalize-value % key-fn)) v)

    :else v))

(defn parse-string
  "Parses a single YAML 1.2 Core Schema document from `input` into a
  `citena.result` envelope.

  Options:
  - `:key-fn` — transforms string mapping keys (default `identity`)
  - `:allow-anchors?` — permits YAML anchors when true (default `false`)
  - `:allow-aliases?` — permits YAML aliases when true (default `false`)
  - `:allow-merge-keys?` — permits YAML merge keys when true (default `false`)
  - `:allow-duplicate-keys?` — permits duplicate mapping keys when true (default `false`)
  - `:max-aliases` — SnakeYAML Engine alias collection cap (default `0`)
  - `:max-code-points` — input code-point cap (default `3145728`)"
  ([input]
   (parse-string input {}))
  ([input {:keys [key-fn allow-anchors? allow-aliases? allow-merge-keys?]
           :or {key-fn identity
                allow-anchors? false
                allow-aliases? false
                allow-merge-keys? false}
           :as opts}]
   (if-not (string? input)
     (result/err :yaml/invalid-input "YAML input must be a string")
     (let [state-ref (volatile! [[] []])
           audit-opts {:allow-anchors? allow-anchors?
                       :allow-aliases? allow-aliases?
                       :allow-merge-keys? allow-merge-keys?}]
       (try
         (let [^LoadSettings settings (build-settings opts)
               ^StreamReader reader (StreamReader. settings ^String input)
               ^Scanner scanner (ScannerImpl. settings reader)
               ^Parser parser (auditing-parser (ParserImpl. settings scanner) state-ref audit-opts)
               composer (Composer. settings parser)
               ^Optional node-opt (.getSingleNode composer)
               disallowed (second @state-ref)]
           (if (seq disallowed)
             (result/errors disallowed)
             (let [loaded (.constructSingleDocument (StandardConstructor. settings) node-opt)]
               (result/ok (normalize-value loaded key-fn)))))
         (catch DuplicateKeyException ex
           (let [disallowed (second @state-ref)]
             (if (seq disallowed)
               (result/errors disallowed)
               (let [mark (.getProblemMark ex)]
                 (result/err :yaml/duplicate-key
                             (.getMessage ex)
                             []
                             (when (.isPresent mark)
                               (mark->span (.get mark))))))))
         (catch YamlEngineException ex
           (let [disallowed (second @state-ref)]
             (if (seq disallowed)
               (result/errors disallowed)
               (result/err :yaml/parse-error (.getMessage ex)))))
         (catch IllegalArgumentException ex
           (result/err :yaml/parse-error (.getMessage ex))))))))

(defn- keyword->yaml-string
  [k]
  (if-let [ns-part (namespace k)]
    (str ns-part "/" (name k))
    (name k)))

(defn- normalize-dump-key
  [k path]
  (cond
    (string? k) (result/ok k)
    (keyword? k) (result/ok (keyword->yaml-string k))
    (or (integer? k) (boolean? k)) (result/ok k)
    :else (result/err :yaml/emit-error
                      (str "Unsupported YAML mapping key type: " (pr-str (type k)))
                      path)))

(defn- prepare-for-dump
  "Recursively converts Clojure data into fresh Java `LinkedHashMap` (with
  lexicographically sorted keys) and `ArrayList` instances so SnakeYAML Engine
  emits deterministic block-style YAML 1.2 with zero anchors or aliases."
  [value path]
  (cond
    (nil? value) (result/ok nil)
    (string? value) (result/ok value)
    (boolean? value) (result/ok value)
    (integer? value) (result/ok value)
    (float? value) (if (or (Double/isNaN (double value))
                           (Double/isInfinite (double value)))
                     (result/err :yaml/emit-error
                                 "YAML emitter does not allow NaN or Infinite floats"
                                 path)
                     (result/ok value))
    (number? value) (result/ok value)
    (keyword? value) (result/ok (keyword->yaml-string value))

    (map? value)
    (result/bind
     (result/collect
      (map (fn [[k v]]
             (result/bind
              (normalize-dump-key k path)
              (fn [dk]
                (result/map-ok
                 (prepare-for-dump v (conj path dk))
                 (fn [dv] [dk dv])))))
           value))
     (fn [entries]
       (let [sorted-entries (sort-by (fn [[k _]] (str k)) entries)
             lhm (LinkedHashMap.)]
         (loop [rem sorted-entries]
           (if-let [[k v] (first rem)]
             (if (.containsKey lhm k)
               (result/err :yaml/duplicate-key
                           (str "Duplicate YAML key after keyword normalization: " (pr-str k))
                           (conj path k))
               (do
                 (.put lhm k v)
                 (recur (rest rem))))
             (result/ok lhm))))))

    (or (set? value) (sequential? value))
    (let [xs (if (set? value) (sort-by pr-str value) value)]
      (result/map-ok
       (result/collect
        (map-indexed (fn [i item] (prepare-for-dump item (conj path i))) xs))
       (fn [items]
         (ArrayList. ^Collection items))))

    :else
    (result/err :yaml/emit-error
                (str "Unsupported value type for YAML 1.2 emission: " (pr-str (type value)))
                path)))

(defn- build-dump-settings
  ^DumpSettings []
  (-> (DumpSettings/builder)
      (.setSchema (CoreSchema.))
      (.setDefaultFlowStyle FlowStyle/BLOCK)
      (.setIndent 2)
      (.setIndicatorIndent 2)
      (.setIndentWithIndicator true)
      (.setSplitLines false)
      (.setMultiLineFlow false)
      (.setUseUnicodeEncoding true)
      (.setBestLineBreak "\n")
      (.setDereferenceAliases Boolean/TRUE)
      (.build)))

(defn emit-string
  "Serializes `value` into a deterministic YAML 1.2 Core Schema string in
  canonical block style with sorted keys, keyword-to-string conversion, and
  zero anchors, aliases, or merge keys, wrapped in a `citena.result` envelope."
  [value]
  (result/bind
   (prepare-for-dump value [])
   (fn [prepared]
     (try
       (let [dumped (.dumpToString (Dump. (build-dump-settings)) prepared)]
         (result/ok (if (and (pos? (count dumped))
                             (not= \newline (.charAt dumped (dec (count dumped)))))
                      (str dumped "\n")
                      dumped)))
       (catch YamlEngineException ex
         (result/err :yaml/emit-error (.getMessage ex)))
       (catch Exception ex
         (result/err :yaml/emit-error (.getMessage ex)))))))
