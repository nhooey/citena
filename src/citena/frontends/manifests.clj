(ns citena.frontends.manifests
  "Standalone manifest authoring frontend (`:manifests`) lowering `sources.yaml`,
  `citations.yaml`, optional `watch.yaml`, and optional observation `ledger`
  files into canonical `citena` project inputs."
  (:require
   [cheshire.core :as json]
   [citena.ledger :as ledger]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.utf8 :as utf8]
   [citena.watch :as watch]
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

(defn parse-yaml-file
  "Decodes `content` as strict UTF-8 and parses it as YAML 1.2."
  [rel-path content]
  (result/bind
   (decode-file-content content [rel-path])
   #(parse-yaml-string % [rel-path])))

(defn- validate-schema-artifact
  [raw-project {:keys [map-key schema-key path nil-value]
                :or {nil-value nil}}]
  (let [raw (get raw-project map-key)]
    (if (nil? raw)
      (result/ok nil-value)
      (let [decoded (schema/decode schema-key raw)]
        (result/map-error-path (schema/validate schema-key decoded) path)))))

(defn load-sources
  "Validates `:citena/SourcesCatalog` from `:sources` on `raw-project`."
  [raw-project]
  (validate-schema-artifact raw-project
                            {:map-key :sources
                             :schema-key :citena/SourcesCatalog
                             :path [:sources]}))

(defn load-citations-manifest
  "Validates `:citena/CitationsManifest` from `:citations` on `raw-project`."
  [raw-project]
  (validate-schema-artifact raw-project
                            {:map-key :citations
                             :schema-key :citena/CitationsManifest
                             :path [:citations]}))

(defn load-ledgers
  "Validates observation ledgers from `:ledgers` on `raw-project`."
  [raw-project opts]
  (let [ledger-detail-schemas (:ledger-detail-schemas opts)
        registry (or (:registry opts) (schema/base-registry))
        as-of (:as-of opts)
        raw-entries (if (vector? (:ledgers raw-project))
                      (:ledgers raw-project)
                      [])]
    (result/collect
     (map-indexed
      (fn [idx raw]
        (let [decoded (schema/decode :citena/Ledger raw {:registry registry})]
          (result/map-error-path
           (ledger/validate-ledger decoded
                                   {:ledger-detail-schemas ledger-detail-schemas
                                    :registry registry
                                    :as-of as-of})
           [:ledgers idx])))
      raw-entries))))

(defn- validate-watch-globs
  [entries]
  (let [errs (into []
                   (mapcat (fn [[entry-idx entry]]
                             (keep-indexed
                              (fn [pat-idx pat]
                                (first (result/errors-at (watch/validate-glob-pattern pat)
                                                         [:watch entry-idx :patterns pat-idx])))
                              (:patterns entry))))
                   (map-indexed vector entries))]
    (if (seq errs)
      (result/errors errs)
      (result/ok entries))))

(defn load-watch-lock
  "Validates `:citena/WatchLockDocument` from `:watch-lock` (or `:watch_lock`)
  on `raw-project`."
  [raw-project]
  (let [raw (or (:watch-lock raw-project) (:watch_lock raw-project))]
    (if (nil? raw)
      (result/ok nil)
      (let [decoded (schema/decode :citena/WatchLockDocument raw)]
        (result/map-error-path (schema/validate :citena/WatchLockDocument decoded)
                               [:watch_lock])))))

(defn load-watch
  "Validates `:citena/WatchDocument` and its glob patterns from `:watch` on
  `raw-project`."
  [raw-project]
  (result/let-ok [valid (validate-schema-artifact raw-project
                                                  {:map-key :watch
                                                   :schema-key :citena/WatchDocument
                                                   :path [:watch]
                                                   :nil-value {:schema_version 1 :watch []}})]
    (validate-watch-globs (:watch valid))))

(defn find-first-file
  "Returns `[rel-path content]` for the first matching candidate path in `raw-files`."
  [raw-files candidates]
  (some (fn [rel]
          (when (contains? raw-files rel)
            [rel (get raw-files rel)]))
        candidates))

(defn- collect-ledger-files
  [raw-files]
  (let [top (when (contains? raw-files "ledger.yaml")
              [["ledger.yaml" (get raw-files "ledger.yaml")]])
        nested (->> raw-files
                    (filter (fn [[k _]]
                              (and (string? k)
                                   (string/starts-with? k "ledgers/")
                                   (string/ends-with? k ".yaml"))))
                    (sort-by key))]
    (vec (concat top nested))))

(defn lower-project-files
  "Lowers standalone YAML 1.2 manifest files (`sources.yaml`, `citations.yaml`,
  `watch.yaml`, `watch.lock.yaml`, `ledger.yaml`, `ledgers/*.yaml`) from an
  in-memory `raw-files` map into canonical `citena` project inputs
  `{:sources :citations :ledgers :watch :watch-lock}`."
  ([raw-files]
   (lower-project-files raw-files {}))
  ([raw-files opts]
   (if-not (map? raw-files)
     (result/err :frontend/invalid-raw-files "raw-files must be a map of {relative-path content}")
     (let [[src-path src-raw] (find-first-file raw-files ["sources.yaml"])
           [cit-path cit-raw] (find-first-file raw-files ["citations.yaml"])
           [watch-path watch-raw] (find-first-file raw-files ["watch.yaml"])
           [watch-lock-path watch-lock-raw] (find-first-file raw-files ["watch.lock.yaml"])
           ledger-entries (collect-ledger-files raw-files)]
       (result/let-ok [[parsed-src parsed-cit parsed-watch parsed-watch-lock parsed-ledgers]
                       (result/collect
                        [(if src-path (parse-yaml-file src-path src-raw) (result/ok nil))
                         (if cit-path (parse-yaml-file cit-path cit-raw) (result/ok nil))
                         (if watch-path
                           (result/bind
                            (parse-yaml-file watch-path watch-raw)
                            (fn [v]
                              (if (nil? v)
                                (result/err :schema/invalid
                                            "watch.yaml must contain a mapping with schema_version and watch"
                                            [:watch])
                                (result/ok v))))
                           (result/ok nil))
                         (if watch-lock-path
                           (result/bind
                            (parse-yaml-file watch-lock-path watch-lock-raw)
                            (fn [v]
                              (if (nil? v)
                                (result/err :schema/invalid
                                            "watch.lock.yaml must contain a mapping with schema_version and locks"
                                            [:watch_lock])
                                (result/ok v))))
                           (result/ok nil))
                         (result/collect
                          (map (fn [[lp lraw]]
                                 (parse-yaml-file lp lraw))
                               ledger-entries))])
                       [valid-src valid-cit valid-watch valid-watch-lock valid-ledgers]
                       (result/collect
                        [(load-sources (when (some? parsed-src) {:sources parsed-src}))
                         (load-citations-manifest (when (some? parsed-cit) {:citations parsed-cit}))
                         (load-watch (when (some? parsed-watch) {:watch parsed-watch}))
                         (load-watch-lock (when (some? parsed-watch-lock) {:watch-lock parsed-watch-lock}))
                         (load-ledgers (when (seq parsed-ledgers) {:ledgers parsed-ledgers}) opts)])]
         (result/ok
          (medley/assoc-some {}
                             :sources valid-src
                             :citations valid-cit
                             :watch (when (seq valid-watch) {:schema_version 1 :watch valid-watch})
                             :watch-lock valid-watch-lock
                             :ledgers (when (seq valid-ledgers) valid-ledgers))))))))

(defrecord ManifestsFrontend [])

(defn frontend
  "Constructs the built-in `:manifests` authoring frontend."
  []
  (->ManifestsFrontend))
