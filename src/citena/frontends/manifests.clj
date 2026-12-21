(ns citena.frontends.manifests
  "Standalone manifest authoring frontend (`:manifests`) lowering `sources.yaml`,
  `citations.yaml`, optional `watch.yaml`, and optional observation `ledger`
  files into canonical `citena` project inputs."
  (:require
   [cheshire.core :as json]
   [citena.drift :as drift]
   [citena.ledger :as ledger]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

(defn parse-yaml-string
  "Parses a YAML 1.2 string and prefixes any parse errors with `path`."
  [s path]
  (result/map-error-path (yaml/parse-string s) path))

(defn parse-json-string
  "Parses a JSON string strictly via Cheshire and prefixes any errors with `path`."
  [s path]
  (if-not (string? s)
    (result/err :api/invalid-json "JSON input must be a string" path)
    (try
      (result/ok (json/parse-string s))
      (catch Exception ex
        (result/err :api/invalid-json
                    (str "Failed to parse JSON: " (.getMessage ex))
                    path)))))

(defn decode-file-content
  "Normalizes a raw file entry (UTF-8 `String` or `byte[]`) into a strict UTF-8
  string, failing closed with `path` on invalid UTF-8 or non-string/bytes input."
  [content path]
  (cond
    (string? content) (result/ok content)
    (bytes? content) (result/map-error-path
                      (utf8/decode-strict content {:error-code :frontend/invalid-utf8
                                                   :error-prefix (str "Invalid UTF-8 in " (first path))})
                      path)
    :else (result/err :frontend/invalid-file
                      "Raw file content must be a UTF-8 string or byte array"
                      path)))

(defn parse-structured-file
  "Parses a raw YAML or JSON file entry based on `rel-path` extension."
  [rel-path content]
  (result/bind
   (decode-file-content content [rel-path])
   (fn [text]
     (if (string/ends-with? (string/lower-case rel-path) ".json")
       (parse-json-string text [rel-path])
       (parse-yaml-string text [rel-path])))))

(defn- load-schema-artifact
  [raw-project {:keys [text-key text-present-fn parser-fn map-keys schema-key path nil-value reject-nil-from-text?]
                :or {text-present-fn contains?
                     nil-value nil
                     reject-nil-from-text? false}}]
  (let [has-text? (text-present-fn raw-project text-key)
        raw-res (if has-text?
                  (parser-fn (get raw-project text-key) path)
                  (result/ok (first (remove nil? (map #(get raw-project %) map-keys)))))]
    (result/let-ok [raw raw-res]
      (if (and (nil? raw) (not (and reject-nil-from-text? has-text?)))
        (result/ok nil-value)
        (let [decoded (schema/decode schema-key raw)]
          (result/map-error-path (schema/validate schema-key decoded) path))))))

(defn load-sources
  "Loads and validates `:citena/SourcesCatalog` from `:sources-yaml` or `:sources`."
  [raw-project]
  (load-schema-artifact raw-project
                        {:text-key :sources-yaml
                         :parser-fn parse-yaml-string
                         :map-keys [:sources]
                         :schema-key :citena/SourcesCatalog
                         :path [:sources]}))

(defn load-citations-manifest
  "Loads and validates `:citena/CitationsManifest` from `:citations-yaml` or `:citations`."
  [raw-project]
  (load-schema-artifact raw-project
                        {:text-key :citations-yaml
                         :parser-fn parse-yaml-string
                         :map-keys [:citations]
                         :schema-key :citena/CitationsManifest
                         :path [:citations]}))

(defn load-ledgers
  "Loads and validates observation ledgers from `:ledgers-yaml`, `:ledgers`, or `:ledger`."
  [raw-project opts]
  (let [ledger-detail-schemas (:ledger-detail-schemas opts)
        registry (or (:registry opts) (schema/base-registry))
        as-of (:as-of opts)
        raw-entries (cond
                      (seq (:ledgers-yaml raw-project))
                      (map-indexed (fn [i s]
                                     (parse-yaml-string s [:ledgers i]))
                                   (:ledgers-yaml raw-project))

                      (vector? (:ledgers raw-project))
                      (map result/ok (:ledgers raw-project))

                      (some? (:ledger raw-project))
                      [(result/ok (:ledger raw-project))]

                      :else
                      [])]
    (result/collect
     (map-indexed
      (fn [idx res]
        (result/bind
         res
         (fn [raw]
           (let [decoded (schema/decode :citena/Ledger raw {:registry registry})]
             (result/map-error-path
              (ledger/validate-ledger decoded
                                      {:ledger-detail-schemas ledger-detail-schemas
                                       :registry registry
                                       :as-of as-of})
              [:ledgers idx])))))
      raw-entries))))

(defn load-synth-lock
  "Loads and validates `:citena/SynthLock` from `:synth-lock-json`, `:synth-lock`, or `:synth_lock`."
  [raw-project]
  (load-schema-artifact raw-project
                        {:text-key :synth-lock-json
                         :text-present-fn #(some? (get %1 %2))
                         :parser-fn parse-json-string
                         :map-keys [:synth-lock :synth_lock]
                         :schema-key :citena/SynthLock
                         :path [:synth-lock]}))

(defn- validate-watch-globs
  [entries]
  (let [errs (into []
                   (mapcat (fn [[entry-idx entry]]
                             (keep-indexed
                              (fn [pat-idx pat]
                                (first (result/errors-at (drift/validate-glob-pattern pat)
                                                         [:watch entry-idx :patterns pat-idx])))
                              (:patterns entry))))
                   (map-indexed vector entries))]
    (if (seq errs)
      (result/errors errs)
      (result/ok entries))))

(defn load-watch
  "Loads and validates `:citena/WatchDocument` and its glob patterns from
  `:watch-yaml` or `:watch`."
  [raw-project]
  (result/let-ok [valid (load-schema-artifact raw-project
                                              {:text-key :watch-yaml
                                               :parser-fn parse-yaml-string
                                               :map-keys [:watch]
                                               :schema-key :citena/WatchDocument
                                               :path [:watch]
                                               :nil-value []
                                               :reject-nil-from-text? true})]
    (validate-watch-globs (if (map? valid) (:watch valid) valid))))

(defn find-first-file
  "Returns `[rel-path content]` for the first matching candidate path in `raw-files`."
  [raw-files candidates]
  (some (fn [rel]
          (when (contains? raw-files rel)
            [rel (get raw-files rel)]))
        candidates))

(defn- collect-ledger-files
  [raw-files]
  (let [top (keep (fn [rel]
                    (when (contains? raw-files rel)
                      [rel (get raw-files rel)]))
                  ["ledger.yaml" "ledger.yml" "ledger.json"])
        nested (->> raw-files
                    (filter (fn [[k _]]
                              (and (string? k)
                                   (string/starts-with? k "ledgers/")
                                   (or (string/ends-with? k ".yaml")
                                       (string/ends-with? k ".yml")
                                       (string/ends-with? k ".json")))))
                    (sort-by key))]
    (vec (concat top nested))))

(defn lower-project-files
  "Lowers standalone manifest files (`sources.*`, `citations.*`, `watch.*`,
  `ledger.*`, `ledgers/*`) from an in-memory `raw-files` map into canonical
  `citena` project inputs `{:sources :citations :ledgers :watch}`."
  ([raw-files]
   (lower-project-files raw-files {}))
  ([raw-files opts]
   (if-not (map? raw-files)
     (result/err :frontend/invalid-raw-files "raw-files must be a map of {relative-path content}")
     (let [[src-path src-raw] (find-first-file raw-files ["sources.yaml" "sources.yml" "sources.json"])
           [cit-path cit-raw] (find-first-file raw-files ["citations.yaml" "citations.yml" "citations.json"])
           [watch-path watch-raw] (find-first-file raw-files ["watch.yaml" "watch.yml" "watch.json"])
           ledger-entries (collect-ledger-files raw-files)]
       (result/let-ok [[parsed-src parsed-cit parsed-watch parsed-ledgers]
                       (result/collect
                        [(if src-path (parse-structured-file src-path src-raw) (result/ok nil))
                         (if cit-path (parse-structured-file cit-path cit-raw) (result/ok nil))
                         (if watch-path (parse-structured-file watch-path watch-raw) (result/ok nil))
                         (result/collect
                          (map (fn [[lp lraw]]
                                 (parse-structured-file lp lraw))
                               ledger-entries))])
                       [valid-src valid-cit valid-watch valid-ledgers]
                       (result/collect
                        [(load-sources (when (some? parsed-src) {:sources parsed-src}))
                         (load-citations-manifest (when (some? parsed-cit) {:citations parsed-cit}))
                         (load-watch (when (some? parsed-watch) {:watch parsed-watch}))
                         (load-ledgers (when (seq parsed-ledgers) {:ledgers parsed-ledgers}) opts)])]
         (result/ok
          (medley/assoc-some {}
                             :sources valid-src
                             :citations valid-cit
                             :watch (when (seq valid-watch) valid-watch)
                             :ledgers (when (seq valid-ledgers) valid-ledgers))))))))

(defrecord ManifestsFrontend [])

(defn frontend
  "Constructs the built-in `:manifests` authoring frontend."
  []
  (->ManifestsFrontend))
