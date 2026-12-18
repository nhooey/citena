(ns citena.yaml
  "Strict YAML 1.2 Core Schema loader backed by `org.snakeyaml/snakeyaml-engine`.

  Preserves ISO-8601 dates/timestamps and YAML 1.1 booleans (`on`, `off`, `yes`,
  `no`) as strings, decodes sequences to Clojure vectors and mappings to plain
  Clojure maps, rejects duplicate keys, and disables anchors, aliases, and merge
  keys by default."
  (:require
   [citena.result :as result])
  (:import
   (java.util List Map Set)
   (org.snakeyaml.engine.v2.api Load LoadSettings)
   (org.snakeyaml.engine.v2.api.lowlevel Parse)
   (org.snakeyaml.engine.v2.events Event$ID NodeEvent ScalarEvent)
   (org.snakeyaml.engine.v2.exceptions DuplicateKeyException Mark YamlEngineException)
   (org.snakeyaml.engine.v2.schema CoreSchema)))

(def ^:private merge-tag "tag:yaml.org,2002:merge")

(defn- mark->span
  [^Mark mark]
  (when mark
    {:line (inc (.getLine mark))
     :column (inc (.getColumn mark))
     :index (.getIndex mark)}))

(defn- event->span
  [event]
  (when event
    (let [opt (.getStartMark event)]
      (when (.isPresent opt)
        (mark->span (.get opt))))))

;; Security bootstrap defaults mirror `resources/citena/defaults.yaml`
;; because `citena.defaults` depends on `citena.yaml`.
;; `citena.yaml-test` enforces parity between these constants and the YAML file.
(def bootstrap-defaults
  "Default YAML loader security settings mirroring `resources/citena/defaults.yaml`."
  {:allow-duplicate-keys? false
   :max-aliases 0
   :max-code-points 3145728})

(defn- build-settings
  [{:keys [allow-duplicate-keys? max-aliases max-code-points]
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

(defn- scan-disallowed-events
  "Scans the YAML event stream to reject anchors, aliases, and merge keys."
  [input ^LoadSettings settings {:keys [allow-anchors? allow-aliases? allow-merge-keys?]
                                 :or {allow-anchors? false
                                      allow-aliases? false
                                      allow-merge-keys? false}}]
  (let [events (iterator-seq (.iterator (.parseString (Parse. settings) input)))]
    (loop [remaining events
           stack []
           errors []]
      (if-let [event (first remaining)]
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
          (recur (rest remaining) next-stack next-errors))
        errors))))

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
  ([input {:keys [key-fn] :or {key-fn identity} :as opts}]
   (if-not (string? input)
     (result/err :yaml/invalid-input "YAML input must be a string")
     (try
       (let [settings (build-settings opts)
             disallowed (scan-disallowed-events input settings opts)]
         (if (seq disallowed)
           (result/errors disallowed)
           (let [loaded (.loadFromString (Load. settings) input)]
             (result/ok (normalize-value loaded key-fn)))))
       (catch DuplicateKeyException ex
         (let [mark (.getProblemMark ex)]
           (result/err :yaml/duplicate-key
                       (.getMessage ex)
                       []
                       (when (.isPresent mark)
                         (mark->span (.get mark))))))
       (catch YamlEngineException ex
         (result/err :yaml/parse-error (.getMessage ex)))
       (catch IllegalArgumentException ex
         (result/err :yaml/parse-error (.getMessage ex)))))))
