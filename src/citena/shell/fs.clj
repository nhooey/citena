(ns citena.shell.fs
  "Thin filesystem shell for strict YAML/JSON manifest loading and atomic,
  containment-checked artifact writing under `--out DIR`."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.emit :as emit]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.string :as string])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files LinkOption NoSuchFileException Path StandardCopyOption)
   (java.nio.file.attribute FileAttribute)
   (java.util Arrays)))

(def ^:private no-links
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private empty-links
  (into-array LinkOption []))

(def ^:private empty-attrs
  (into-array FileAttribute []))

(def ^:private atomic-move-opts
  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))

(def ^:private replace-move-opts
  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))

(defn read-utf8-file
  "Strictly reads `file-path` as UTF-8 enforcing `limits.max_file_bytes`."
  ([file-path]
   (read-utf8-file file-path {}))
  ([file-path {:keys [max-file-bytes]}]
   (let [limit (long (or max-file-bytes (:max_file_bytes (defaults/section :limits))))]
     (try
       (let [p (Path/of ^String (str file-path) (into-array String []))]
         (cond
           (not (Files/exists p empty-links))
           (result/err :fs/not-found (str "File not found: " file-path))

           (not (Files/isRegularFile p empty-links))
           (result/err :fs/io-error (str "Path is not a regular file: " file-path))

           (> (Files/size p) limit)
           (result/err :fs/file-too-large
                       (str "File exceeds max_file_bytes (" limit "): " file-path))

           :else
           (utf8/decode-strict (Files/readAllBytes p)
                               {:error-code :fs/invalid-utf8
                                :error-prefix (str "Invalid UTF-8 in " file-path)})))
       (catch IOException ex
         (result/err :fs/io-error (str "Failed to read " file-path ": " (.getMessage ex))))))))

(defn read-yaml-file
  "Reads and parses a YAML 1.2 file strictly via `citena.yaml`."
  ([file-path]
   (read-yaml-file file-path {}))
  ([file-path opts]
   (result/bind (read-utf8-file file-path opts)
                #(result/map-error-path (yaml/parse-string % opts) [file-path]))))

(defn read-json-file
  "Reads and parses a JSON file strictly via `cheshire.core`."
  ([file-path]
   (read-json-file file-path {}))
  ([file-path opts]
   (result/bind (read-utf8-file file-path opts)
                (fn [text]
                  (try
                    (result/ok (json/parse-string text))
                    (catch Exception ex
                      (result/err :fs/json-parse-error
                                  (str "Failed to parse JSON in " file-path ": " (.getMessage ex))
                                  [file-path])))))))

(defn- existing-file
  [project-dir candidates]
  (some (fn [rel]
          (let [p (.resolve (Path/of ^String (str project-dir) (into-array String [])) ^String rel)]
            (when (Files/exists p empty-links)
              (str p))))
        candidates))

(defn- load-optional-raw
  [explicit-path project-dir fallback-rels label]
  (let [chosen (or explicit-path (existing-file project-dir fallback-rels))]
    (if (nil? chosen)
      (result/ok nil)
      (let [is-json? (string/ends-with? (string/lower-case chosen) ".json")]
        (result/map-ok
         (read-utf8-file chosen)
         (fn [content]
           {:path chosen
            :content content
            :json? is-json?
            :label label}))))))

(defn- canonical-out-dir
  [^String out-dir create?]
  (try
    (let [raw (.toAbsolutePath (Path/of out-dir (into-array String [])))]
      (when (and create? (not (Files/exists raw empty-links)))
        (Files/createDirectories raw empty-attrs))
      (if (Files/exists raw empty-links)
        (let [real (.toRealPath raw empty-links)]
          (if (Files/isDirectory real empty-links)
            (result/ok real)
            (result/err :fs/invalid-out-dir (str "Output path is not a directory: " out-dir))))
        (result/ok (.normalize raw))))
    (catch IOException ex
      (result/err :fs/io-error (str "Failed to resolve output directory " out-dir ": " (.getMessage ex))))))

(defn- check-output-symlink
  [^Path nxt ^Path out-real raw-rel]
  (try
    (let [real (.toRealPath nxt empty-links)]
      (if (.startsWith real out-real)
        (result/ok real)
        (result/err :fs/symlink-escape
                    (str "Pre-existing symlink escapes --out directory: " raw-rel))))
    (catch NoSuchFileException _
      ;; Dangling symlink: inspect link target strictly.
      (let [target (.normalize (.resolve (.getParent nxt) (Files/readSymbolicLink nxt)))]
        (if (.startsWith target out-real)
          (result/ok target)
          (result/err :fs/symlink-escape
                      (str "Pre-existing dangling symlink escapes --out directory: " raw-rel)))))
    (catch IOException ex
      (result/err :fs/io-error
                  (str "Failed to inspect output path " raw-rel ": " (.getMessage ex))))))

(defn- validate-output-target
  [^Path out-real raw-rel]
  (result/bind
   (emit/normalize-relative-path raw-rel)
   (fn [norm-rel]
     (let [segments (string/split norm-rel #"/+")]
       (loop [cur out-real
              remaining segments]
         (if-let [seg (first remaining)]
           (let [nxt (.resolve cur ^String seg)]
             (cond
               (not (.startsWith (.normalize nxt) out-real))
               (result/err :fs/path-escape
                           (str "Output path escapes --out directory: " raw-rel))

               (Files/isSymbolicLink nxt)
               (let [sym-res (check-output-symlink nxt out-real raw-rel)]
                 (if (result/err? sym-res)
                   sym-res
                   (recur (:value sym-res) (rest remaining))))

               :else
               (recur nxt (rest remaining))))
           (result/ok {:rel norm-rel
                       :target cur})))))))

(defn- resolve-configured-lock-rel
  [dir cfg-map]
  (let [raw-lock (or (get-in cfg-map [:synthesis :lock_path])
                     (get-in cfg-map ["synthesis" "lock_path"]))]
    (if (and (some? raw-lock) (string? raw-lock))
      (result/bind
       (canonical-out-dir (str dir) false)
       (fn [^Path dir-real]
         (result/map-ok
          (validate-output-target dir-real raw-lock)
          :rel)))
      (result/ok (or (:lock_path (defaults/section :synthesis))
                     "synth.lock.json")))))

(defn read-project-dir
  "Reads project manifests from `project-dir` (or explicit flag overrides)
  into a raw project map suitable for `citena.api/load-project`."
  [project-dir {:keys [config sources citations document ledgers lock watch]}]
  (let [dir (or project-dir ".")
        config-res (if (and (some? config) (string/blank? config))
                     (result/err :fs/not-found "Configuration file path must not be blank")
                     (load-optional-raw config dir ["citena.yaml" "citena.yml" "citena.json"] :config))
        parsed-cfg-res (result/bind
                        config-res
                        (fn [cfg]
                          (if (nil? cfg)
                            (result/ok nil)
                            (result/bind
                             (if (:json? cfg)
                               (read-json-file (:path cfg))
                               (result/map-error-path (yaml/parse-string (:content cfg)) [(:path cfg)]))
                             (fn [v]
                               (if (map? v)
                                 (result/ok {:path (:path cfg) :value v})
                                 (result/err :defaults/invalid-override
                                             (str "Configuration file must contain a mapping: " (:path cfg))
                                             [(:path cfg)])))))))
        lock-rel-res (if (some? lock)
                       (result/ok nil)
                       (result/bind
                        parsed-cfg-res
                        (fn [cfg-info]
                          (resolve-configured-lock-rel dir (:value cfg-info)))))
        sources-res (load-optional-raw sources dir ["sources.yaml" "sources.yml" "sources.json"] :sources)
        citations-res (load-optional-raw citations dir ["citations.yaml" "citations.yml" "citations.json"] :citations)
        document-res (load-optional-raw document dir ["document.yaml" "document.yml" "ir.yaml" "ir.yml" "ir.json"] :document)
        lock-res (result/bind
                  lock-rel-res
                  (fn [lock-rel]
                    (load-optional-raw lock dir [(or lock-rel "synth.lock.json")] :synth-lock)))
        watch-res (load-optional-raw watch dir ["watch.yaml" "watch.yml" "watch.json"] :watch)
        ledger-paths (cond
                       (seq ledgers) (vec ledgers)
                       (existing-file dir ["ledger.yaml" "ledger.yml" "ledger.json"])
                       [(existing-file dir ["ledger.yaml" "ledger.yml" "ledger.json"])]
                       :else [])
        ledgers-res (result/collect
                     (map (fn [lp]
                            (let [is-json? (string/ends-with? (string/lower-case lp) ".json")]
                              (if is-json?
                                (read-json-file lp)
                                (read-utf8-file lp))))
                          ledger-paths))
        errs (vec (concat (when (result/err? parsed-cfg-res) (:errors parsed-cfg-res))
                          (when (and (result/ok? parsed-cfg-res) (result/err? lock-rel-res)) (:errors lock-rel-res))
                          (when (result/err? sources-res) (:errors sources-res))
                          (when (result/err? citations-res) (:errors citations-res))
                          (when (result/err? document-res) (:errors document-res))
                          (when (and (result/ok? lock-rel-res) (result/err? lock-res)) (:errors lock-res))
                          (when (result/err? watch-res) (:errors watch-res))
                          (when (result/err? ledgers-res) (:errors ledgers-res))))]
    (if (seq errs)
      (result/errors errs)
      (let [cfg-info (:value parsed-cfg-res)
            lock-rel (:value lock-rel-res)
            src (:value sources-res)
            cit (:value citations-res)
            doc (:value document-res)
            lck (:value lock-res)
            wt (:value watch-res)
            l-vals (:value ledgers-res)
            parsed-src (when src
                         (if (:json? src)
                           (read-json-file (:path src))
                           (result/ok nil)))
            parsed-cit (when cit
                         (if (:json? cit)
                           (read-json-file (:path cit))
                           (result/ok nil)))
            parsed-doc (when doc
                         (if (:json? doc)
                           (read-json-file (:path doc))
                           (result/ok nil)))
            parsed-watch (when (and wt (:json? wt))
                           (result/bind
                            (read-json-file (:path wt))
                            (fn [v]
                              (if (or (vector? v) (map? v))
                                (result/ok v)
                                (result/err :schema/invalid
                                            (str "Watch file must contain a sequence or mapping: " (:path wt))
                                            [:watch])))))
            parse-errs (vec (concat (when (and parsed-src (result/err? parsed-src)) (:errors parsed-src))
                                    (when (and parsed-cit (result/err? parsed-cit)) (:errors parsed-cit))
                                    (when (and parsed-doc (result/err? parsed-doc)) (:errors parsed-doc))
                                    (when (and parsed-watch (result/err? parsed-watch)) (:errors parsed-watch))))]
        (if (seq parse-errs)
          (result/errors parse-errs)
          (let [json-ledgers (filterv map? l-vals)
                yaml-ledgers (filterv string? l-vals)]
            (result/ok
             (cond-> {:project-dir dir
                      :lock-path (or lock (str (.resolve (Path/of ^String dir (into-array String []))
                                                         ^String (or lock-rel "synth.lock.json"))))}
               (some? cfg-info) (assoc :defaults (:value cfg-info)
                                       :config-path (:path cfg-info))
               (and src (:json? src)) (assoc :sources (:value parsed-src))
               (and src (not (:json? src))) (assoc :sources-yaml (:content src))
               (and cit (:json? cit)) (assoc :citations (:value parsed-cit))
               (and cit (not (:json? cit))) (assoc :citations-yaml (:content cit))
               (and doc (:json? doc)) (assoc :ir (:value parsed-doc))
               (and doc (not (:json? doc))) (assoc :document-yaml (:content doc))
               (some? lck) (assoc :synth-lock-json (:content lck))
               (and wt (:json? wt)) (assoc :watch (:value parsed-watch))
               (and wt (not (:json? wt))) (assoc :watch-yaml (:content wt))
               (seq yaml-ledgers) (assoc :ledgers-yaml yaml-ledgers)
               (seq json-ledgers) (assoc :ledgers json-ledgers)))))))))

(defn- write-single-atomic!
  [^Path target ^bytes new-bytes]
  (let [parent (.getParent target)]
    (when (and parent (not (Files/exists parent empty-links)))
      (Files/createDirectories parent empty-attrs))
    (if (and (Files/exists target no-links)
             (Files/isRegularFile target no-links)
             (Arrays/equals (Files/readAllBytes target) new-bytes))
      :unchanged
      (let [tmp (Files/createTempFile parent ".citena-tmp-" ".part" empty-attrs)]
        (try
          (Files/write tmp new-bytes (into-array java.nio.file.OpenOption []))
          (try
            (Files/move tmp target atomic-move-opts)
            (catch AtomicMoveNotSupportedException _
              (Files/move tmp target replace-move-opts)))
          :written
          (finally
            (try
              (Files/deleteIfExists tmp)
              (catch IOException _ nil))))))))

(defn write-outputs-atomically!
  "Validates every emitted `{relative-path -> utf8-content}` target strictly
  under `out-dir` (rejecting absolute paths, `..`, and escaping pre-existing
  symlinks) before writing only changed files atomically via a temp file in the
  target directory and `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`."
  [out-dir files-map]
  (if-not (map? files-map)
    (result/err :fs/invalid-outputs "Output files map must be a map")
    (result/bind
     (canonical-out-dir (str out-dir) true)
     (fn [^Path out-real]
       (result/bind
        (result/collect
         (map (fn [[raw-rel content]]
                (if-not (string? content)
                  (result/err :fs/invalid-content
                              (str "Emitted content must be a UTF-8 string for " raw-rel))
                  (result/map-ok
                   (validate-output-target out-real raw-rel)
                   (fn [entry]
                     (assoc entry :bytes (.getBytes ^String content StandardCharsets/UTF_8))))))
              (sort-by (comp str key) files-map)))
        (fn [targets]
          (try
            (let [outcome (reduce (fn [acc {:keys [rel target bytes]}]
                                    (let [status (write-single-atomic! target bytes)]
                                      (update acc status conj rel)))
                                  {:written [] :unchanged []}
                                  targets)]
              (result/ok (assoc outcome :out-dir (str out-real))))
            (catch IOException ex
              (result/err :fs/io-error
                          (str "Failed to write emitted output: " (.getMessage ex)))))))))))

(defn check-outputs
  "Read-only drift check for `citena build --check`, rejecting escaping paths
  or symlinks and reporting `:missing`, `:changed`, and `:unchanged` files."
  [out-dir files-map]
  (result/bind
   (canonical-out-dir (str out-dir) false)
   (fn [^Path out-real]
     (result/bind
      (result/collect
       (map (fn [[raw-rel content]]
              (result/map-ok
               (validate-output-target out-real raw-rel)
               (fn [entry]
                 (assoc entry :bytes (.getBytes ^String content StandardCharsets/UTF_8)))))
            (sort-by (comp str key) files-map)))
      (fn [targets]
        (try
          (let [outcome
                (reduce (fn [acc {:keys [rel ^Path target ^bytes bytes]}]
                          (cond
                            (not (Files/exists target no-links))
                            (update acc :missing conj rel)

                            (not (Files/isRegularFile target no-links))
                            (update acc :changed conj rel)

                            (Arrays/equals (Files/readAllBytes target) bytes)
                            (update acc :unchanged conj rel)

                            :else
                            (update acc :changed conj rel)))
                        {:missing [] :changed [] :unchanged []}
                        targets)]
            (result/ok (assoc outcome
                              :up-to-date? (and (empty? (:missing outcome))
                                                (empty? (:changed outcome)))
                              :out-dir (str out-real))))
          (catch IOException ex
            (result/err :fs/io-error
                        (str "Failed to inspect output directory: " (.getMessage ex))))))))))
