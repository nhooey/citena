(ns citena.shell.fs
  "Thin filesystem shell for strict YAML/JSON manifest loading and atomic,
  containment-checked artifact writing under `--out DIR`."
  (:require
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.emit :as emit]
   [citena.result :as result]
   [citena.shell.containment :as containment]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.string :as string])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files Path StandardCopyOption)
   (java.util Arrays)))

(def ^:private atomic-move-opts
  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))

(def ^:private replace-move-opts
  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))

(defn read-utf8-file
  "Strictly reads `file-path` as UTF-8 enforcing `limits.max_file_bytes` via a
  bounded streaming read."
  ([file-path]
   (read-utf8-file file-path {}))
  ([file-path {:keys [max-file-bytes]}]
   (let [limit (long (or max-file-bytes (:max_file_bytes (defaults/section :limits))))]
     (try
       (let [p (bfs/path (str file-path))]
         (cond
           (not (bfs/exists? p))
           (result/err :fs/not-found (str "File not found: " file-path))

           (not (bfs/regular-file? p))
           (result/err :fs/io-error (str "Path is not a regular file: " file-path))

           :else
           (result/bind
            (containment/read-bounded-bytes
             p limit :fs/file-too-large
             #(str "File exceeds max_file_bytes (" % "): " file-path))
            #(utf8/decode-strict % {:error-code :fs/invalid-utf8
                                    :error-prefix (str "Invalid UTF-8 in " file-path)}))))
       (catch IOException ex
         (result/err :fs/io-error (str "Failed to read " file-path ": " (.getMessage ex))))))))

(defn- parse-json-string
  [text file-path]
  (try
    (result/ok (json/parse-string text))
    (catch Exception ex
      (result/err :fs/json-parse-error
                  (str "Failed to parse JSON in " file-path ": " (.getMessage ex))
                  [file-path]))))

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
                #(parse-json-string % file-path))))

(defn- existing-file
  [project-dir candidates]
  (some (fn [rel]
          (let [p (bfs/path (str project-dir) rel)]
            (when (bfs/exists? p)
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
  [out-dir create?]
  (try
    (let [raw (bfs/absolutize (bfs/path (str out-dir)))]
      (when (and create? (not (bfs/exists? raw)))
        (bfs/create-dirs raw))
      (if (bfs/exists? raw)
        (let [real (bfs/real-path raw)]
          (if (bfs/directory? real)
            (result/ok real)
            (result/err :fs/invalid-out-dir (str "Output path is not a directory: " out-dir))))
        (result/ok (bfs/normalize raw))))
    (catch IOException ex
      (result/err :fs/io-error (str "Failed to resolve output directory " out-dir ": " (.getMessage ex))))))

(defn- validate-output-target
  [^Path out-real raw-rel]
  (result/bind
   (emit/normalize-relative-path raw-rel)
   (fn [norm-rel]
     (containment/walk-contained-segments
      out-real [] norm-rel
      {:raw-rel raw-rel
       :must-exist? false
       :escape-code :fs/path-escape
       :escape-msg (str "Output path escapes --out directory: " raw-rel)
       :symlink-code :fs/symlink-escape
       :symlink-msg (str "Pre-existing symlink escapes --out directory: " raw-rel)
       :dangling-msg (str "Pre-existing dangling symlink escapes --out directory: " raw-rel)
       :io-code :fs/io-error
       :io-prefix "Failed to inspect output path "}))))

(defn- resolve-configured-lock-rel
  [dir cfg-map]
  (let [raw-lock (or (get-in cfg-map [:synthesis :lock_path])
                     (get-in cfg-map ["synthesis" "lock_path"]))]
    (if (and (some? raw-lock) (string? raw-lock))
      (result/bind
       (canonical-out-dir dir false)
       (fn [^Path dir-real]
         (result/map-ok
          (validate-output-target dir-real raw-lock)
          :rel)))
      (result/ok (or (:lock_path (defaults/section :synthesis))
                     "synth.lock.json")))))

(def ^:private project-manifest-specs
  [{:opt-key :sources
    :fallbacks ["sources.yaml" "sources.yml" "sources.json"]
    :label :sources
    :json-key :sources
    :yaml-key :sources-yaml}
   {:opt-key :citations
    :fallbacks ["citations.yaml" "citations.yml" "citations.json"]
    :label :citations
    :json-key :citations
    :yaml-key :citations-yaml}
   {:opt-key :document
    :fallbacks ["document.yaml" "document.yml" "ir.yaml" "ir.yml" "ir.json"]
    :label :document
    :json-key :ir
    :yaml-key :document-yaml}
   {:opt-key :watch
    :fallbacks ["watch.yaml" "watch.yml" "watch.json"]
    :label :watch
    :json-key :watch
    :yaml-key :watch-yaml
    :validate-json (fn [v file-path]
                     (if (or (vector? v) (map? v))
                       (result/ok v)
                       (result/err :schema/invalid
                                   (str "Watch file must contain a sequence or mapping: " file-path)
                                   [:watch])))}])

(defn- parse-manifest-json
  [{:keys [validate-json]} {:keys [path content json?]}]
  (when json?
    (let [parsed (parse-json-string content path)]
      (if validate-json
        (result/bind parsed #(validate-json % path))
        parsed))))

(defn read-project-dir
  "Reads project manifests from `project-dir` (or explicit flag overrides)
  into a raw project map suitable for `citena.api/load-project`."
  [project-dir {:keys [config ledgers lock] :as opts}]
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
                               (parse-json-string (:content cfg) (:path cfg))
                               (result/map-error-path (yaml/parse-string (:content cfg)) [(:path cfg)]))
                             (fn [v]
                               (if (map? v)
                                 (result/ok {:path (:path cfg) :value v})
                                 (result/err :defaults/invalid-override
                                             (str "Configuration file must contain a mapping: " (:path cfg))
                                             [(:path cfg)])))))))
        lock-rel-res (if (some? lock)
                       (result/ok nil)
                       (result/bind parsed-cfg-res #(resolve-configured-lock-rel dir (:value %))))
        manifest-reads (into {}
                             (map (fn [{:keys [opt-key fallbacks label]}]
                                    [label (load-optional-raw (get opts opt-key) dir fallbacks label)]))
                             project-manifest-specs)
        lock-res (result/bind lock-rel-res
                              #(load-optional-raw lock dir [(or % "synth.lock.json")] :synth-lock))
        ledger-paths (cond
                       (seq ledgers) (vec ledgers)
                       :else (if-let [default-ledger (existing-file dir ["ledger.yaml" "ledger.yml" "ledger.json"])]
                               [default-ledger]
                               []))
        ledgers-res (result/collect
                     (map (fn [lp]
                            (if (string/ends-with? (string/lower-case lp) ".json")
                              (read-json-file lp)
                              (read-utf8-file lp)))
                          ledger-paths))
        phase1-results [parsed-cfg-res
                        (when (result/ok? parsed-cfg-res) lock-rel-res)
                        (:sources manifest-reads)
                        (:citations manifest-reads)
                        (:document manifest-reads)
                        (when (result/ok? lock-rel-res) lock-res)
                        (:watch manifest-reads)
                        ledgers-res]
        errs (into [] (mapcat #(when (and % (result/err? %)) (:errors %))) phase1-results)]
    (if (seq errs)
      (result/errors errs)
      (let [cfg-info (:value parsed-cfg-res)
            lock-rel (:value lock-rel-res)
            lck (:value lock-res)
            l-vals (:value ledgers-res)
            parsed-manifests (mapv (fn [spec]
                                     (let [entry (:value (get manifest-reads (:label spec)))]
                                       {:spec spec
                                        :entry entry
                                        :parsed (when entry (parse-manifest-json spec entry))}))
                                   project-manifest-specs)
            parse-errs (into []
                             (mapcat (fn [{:keys [parsed]}]
                                       (when (and parsed (result/err? parsed))
                                         (:errors parsed))))
                             parsed-manifests)]
        (if (seq parse-errs)
          (result/errors parse-errs)
          (let [json-ledgers (filterv map? l-vals)
                yaml-ledgers (filterv string? l-vals)
                base (cond-> {:project-dir dir
                              :lock-path (or lock (str (bfs/path dir (or lock-rel "synth.lock.json"))))}
                       (some? cfg-info) (assoc :defaults (:value cfg-info)
                                               :config-path (:path cfg-info))
                       (some? lck) (assoc :synth-lock-json (:content lck))
                       (seq yaml-ledgers) (assoc :ledgers-yaml yaml-ledgers)
                       (seq json-ledgers) (assoc :ledgers json-ledgers))]
            (result/ok
             (reduce (fn [acc {:keys [spec entry parsed]}]
                       (cond
                         (nil? entry) acc
                         (:json? entry) (assoc acc (:json-key spec) (:value parsed))
                         :else (assoc acc (:yaml-key spec) (:content entry))))
                     base
                     parsed-manifests))))))))

(defn- write-single-atomic!
  [^Path target ^bytes new-bytes]
  (let [parent (bfs/parent target)]
    (when (and parent (not (bfs/exists? parent)))
      (bfs/create-dirs parent))
    (if (and (bfs/exists? target containment/nofollow-opts)
             (bfs/regular-file? target containment/nofollow-opts)
             (Arrays/equals (Files/readAllBytes target) new-bytes))
      :unchanged
      (let [^Path tmp (bfs/create-temp-file {:dir parent :prefix ".citena-tmp-" :suffix ".part"})]
        (try
          (Files/write tmp new-bytes containment/empty-open-opts)
          ;; Keep raw Files/move: babashka.fs/move follows symlinks and moves into existing directories.
          (try
            (Files/move tmp target atomic-move-opts)
            (catch AtomicMoveNotSupportedException _
              (Files/move tmp target replace-move-opts)))
          :written
          (finally
            (try
              (bfs/delete-if-exists tmp)
              (catch IOException _ nil))))))))

(defn- prepare-output-targets
  [out-dir files-map create?]
  (if-not (map? files-map)
    (result/err :fs/invalid-outputs "Output files map must be a map")
    (result/bind
     (canonical-out-dir out-dir create?)
     (fn [^Path out-real]
       (result/map-ok
        (result/collect
         (map (fn [[raw-rel content]]
                (if-not (string? content)
                  (result/err :fs/invalid-content
                              (str "Emitted content must be a UTF-8 string for " raw-rel))
                  (result/map-ok
                   (validate-output-target out-real raw-rel)
                   #(assoc % :bytes (.getBytes ^String content StandardCharsets/UTF_8)))))
              (sort-by (comp str key) files-map)))
        (fn [targets]
          {:out-real out-real
           :targets targets}))))))

(defn write-bytes-atomically!
  "Validates every `{relative-path -> byte-array}` target strictly under
  `out-dir` (rejecting absolute paths, `..`, and escaping pre-existing
  symlinks) before writing only changed files atomically via a temp file in the
  target directory and `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`."
  [out-dir files-bytes-map]
  (if-not (map? files-bytes-map)
    (result/err :fs/invalid-outputs "Output files map must be a map")
    (result/bind
     (canonical-out-dir out-dir true)
     (fn [^Path out-real]
       (result/bind
        (result/collect
         (map (fn [[raw-rel raw-bytes]]
                (if-not (bytes? raw-bytes)
                  (result/err :fs/invalid-content
                              (str "Emitted content must be a byte array for " raw-rel))
                  (result/map-ok
                   (validate-output-target out-real raw-rel)
                   #(assoc % :bytes raw-bytes))))
              (sort-by (comp str key) files-bytes-map)))
        (fn [targets]
          (try
            (let [outcome (reduce (fn [acc {:keys [rel target bytes]}]
                                    (update acc (write-single-atomic! target bytes) conj rel))
                                  {:written [] :unchanged []}
                                  targets)]
              (result/ok (assoc outcome :out-dir (str out-real))))
            (catch IOException ex
              (result/err :fs/io-error
                          (str "Failed to write emitted output: " (.getMessage ex)))))))))))

(defn write-outputs-atomically!
  "Validates every emitted `{relative-path -> utf8-content}` target strictly
  under `out-dir` (rejecting absolute paths, `..`, and escaping pre-existing
  symlinks) before writing only changed files atomically via a temp file in the
  target directory and `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`."
  [out-dir files-map]
  (result/bind
   (prepare-output-targets out-dir files-map true)
   (fn [{:keys [out-real targets]}]
     (try
       (let [outcome (reduce (fn [acc {:keys [rel target bytes]}]
                               (update acc (write-single-atomic! target bytes) conj rel))
                             {:written [] :unchanged []}
                             targets)]
         (result/ok (assoc outcome :out-dir (str out-real))))
       (catch IOException ex
         (result/err :fs/io-error
                     (str "Failed to write emitted output: " (.getMessage ex))))))))

(defn check-outputs
  "Read-only drift check for `citena build --check`, rejecting escaping paths
  or symlinks and reporting `:missing`, `:changed`, and `:unchanged` files."
  [out-dir files-map]
  (result/bind
   (prepare-output-targets out-dir files-map false)
   (fn [{:keys [out-real targets]}]
     (try
       (let [outcome
             (reduce (fn [acc {:keys [rel ^Path target ^bytes bytes]}]
                       (let [status (cond
                                      (not (bfs/exists? target containment/nofollow-opts)) :missing
                                      (not (bfs/regular-file? target containment/nofollow-opts)) :changed
                                      (Arrays/equals (Files/readAllBytes target) bytes) :unchanged
                                      :else :changed)]
                         (update acc status conj rel)))
                     {:missing [] :changed [] :unchanged []}
                     targets)]
         (result/ok (assoc outcome
                           :up-to-date? (and (empty? (:missing outcome))
                                             (empty? (:changed outcome)))
                           :out-dir (str out-real))))
       (catch IOException ex
         (result/err :fs/io-error
                     (str "Failed to inspect output directory: " (.getMessage ex))))))))
