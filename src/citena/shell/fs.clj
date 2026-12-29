(ns citena.shell.fs
  "Thin filesystem shell for strict YAML/JSON manifest loading and atomic,
  containment-checked artifact writing under `--out DIR`."
  (:require
   [babashka.fs :as bfs]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.emit :as emit]
   [citena.frontend :as frontend]
   [citena.json-parser :as json-parser]
   [citena.result :as result]
   [citena.shell.containment :as containment]
   [citena.shell.sources :as sources]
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

(defn read-yaml-file
  "Reads and parses a YAML 1.2 file strictly via `citena.yaml`."
  ([file-path]
   (read-yaml-file file-path {}))
  ([file-path opts]
   (result/bind (read-utf8-file file-path opts)
                #(result/map-error-path (yaml/parse-string % opts) [file-path]))))

(defn read-json-file
  "Reads and parses a JSON file strictly via `citena.json-parser/parse-json-strict`."
  ([file-path]
   (read-json-file file-path {}))
  ([file-path opts]
   (result/bind (read-utf8-file file-path opts)
                #(json-parser/parse-json-strict
                  %
                  (assoc opts
                         :invalid-json-code :fs/json-parse-error
                         :error-path [file-path])))))

(defn- existing-file
  [project-dir candidates]
  (some (fn [rel]
          (let [p (bfs/path (str project-dir) rel)]
            (when (bfs/exists? p)
              (str p))))
        candidates))

(defn- load-optional-raw
  [explicit-path project-dir fallback-rels]
  (let [chosen (or explicit-path (existing-file project-dir fallback-rels))]
    (if (nil? chosen)
      (result/ok nil)
      (result/map-ok
       (read-utf8-file chosen)
       (fn [content]
         {:path chosen
          :content content})))))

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
                     "synth.lock.yaml")))))

(def ^:private project-manifest-specs
  [{:opt-key :sources
    :fallbacks ["sources.yaml"]
    :raw-rel "sources.yaml"}
   {:opt-key :citations
    :fallbacks ["citations.yaml"]
    :raw-rel "citations.yaml"}
   {:opt-key :document
    :fallbacks ["document.yaml" "ir.yaml"]
    :raw-rel nil}
   {:opt-key :watch
    :fallbacks ["watch.yaml"]
    :raw-rel "watch.yaml"}])

(defn- manifest-raw-rel
  [{:keys [raw-rel]} chosen-path]
  (or raw-rel
      (if (= "ir.yaml" (str (bfs/file-name (bfs/path chosen-path))))
        "ir.yaml"
        "document.yaml")))

(defn read-project-dir
  "Reads YAML 1.2 project manifests (plus machine-generated `synth.lock.yaml`)
  from `project-dir` (or explicit flag overrides) into a `{:raw-files ...}`
  project map routed through `citena.frontend` and `citena.api/load-project`."
  [project-dir {:keys [config ledgers lock] :as opts}]
  (let [dir (or project-dir ".")
        config-res (if (and (some? config) (string/blank? config))
                     (result/err :fs/not-found "Configuration file path must not be blank")
                     (load-optional-raw config dir ["citena.yaml"]))
        parsed-cfg-res (result/bind
                        config-res
                        (fn [cfg]
                          (if (nil? cfg)
                            (result/ok nil)
                            (result/bind
                             (result/map-error-path (yaml/parse-string (:content cfg)) [(:path cfg)])
                             (fn [v]
                               (if (map? v)
                                 (result/ok {:path (:path cfg) :value v})
                                 (result/err :defaults/invalid-override
                                             (str "Configuration file must contain a mapping: " (:path cfg))
                                             [(:path cfg)])))))))
        lock-rel-res (if (some? lock)
                       (result/ok nil)
                       (result/bind parsed-cfg-res #(resolve-configured-lock-rel dir (:value %))))
        manifest-reads (mapv (fn [spec]
                               [spec (load-optional-raw (get opts (:opt-key spec)) dir (:fallbacks spec))])
                             project-manifest-specs)
        lock-res (result/bind lock-rel-res
                              #(load-optional-raw lock dir [(or % "synth.lock.yaml")]))
        ledger-paths (cond
                       (seq ledgers) (vec ledgers)
                       :else (let [top (when-let [p (existing-file dir ["ledger.yaml"])] [p])
                                   ledgers-dir (bfs/path (str dir) "ledgers")
                                   nested (when (and (bfs/exists? ledgers-dir) (bfs/directory? ledgers-dir))
                                            (->> (bfs/list-dir ledgers-dir)
                                                 (filter #(and (bfs/regular-file? %)
                                                               (string/ends-with? (str (bfs/file-name %)) ".yaml")))
                                                 (map str)
                                                 (sort)))]
                               (vec (concat top nested))))
        ledgers-res (result/collect (map read-utf8-file ledger-paths))
        phase1-results (concat [parsed-cfg-res
                                (when (result/ok? parsed-cfg-res) lock-rel-res)
                                (when (result/ok? lock-rel-res) lock-res)
                                ledgers-res]
                               (map second manifest-reads))
        errs (into [] (mapcat #(when (and % (result/err? %)) (:errors %))) phase1-results)]
    (if (seq errs)
      (result/errors errs)
      (let [cfg-info (:value parsed-cfg-res)
            lock-rel (:value lock-rel-res)
            lck (:value lock-res)
            ledger-texts (:value ledgers-res)
            manifest-files (reduce (fn [acc [spec read-res]]
                                     (if-let [{:keys [path content]} (:value read-res)]
                                       (assoc acc (manifest-raw-rel spec path) content)
                                       acc))
                                   {}
                                   manifest-reads)
            ledger-files (into {}
                               (map-indexed (fn [idx content]
                                              [(format "ledgers/%04d.yaml" idx) content]))
                               ledger-texts)
            raw-files (cond-> (merge manifest-files ledger-files)
                        (some? lck) (assoc "synth.lock.yaml" (:content lck)))]
        (result/ok
         (cond-> {:project-dir dir
                  :lock-path (or lock (str (bfs/path dir (or lock-rel "synth.lock.yaml"))))
                  :raw-files raw-files}
           (some? cfg-info) (assoc :defaults (:value cfg-info)
                                   :config-path (:path cfg-info))))))))

(def ^:private manifest-marker-filenames
  ["citena.yaml" "sources.yaml" "citations.yaml" "document.yaml" "ir.yaml" "watch.yaml" "ledger.yaml"])

(defn dir-has-manifests?
  "Returns true when `dir` is an existing directory containing at least one
  recognized `.yaml` project manifest (or `ledgers/*.yaml`)."
  [dir]
  (let [p (bfs/path (str dir))]
    (boolean
     (and (bfs/exists? p)
          (bfs/directory? p)
          (or (some #(let [cand (bfs/path p %)]
                       (and (bfs/exists? cand) (bfs/regular-file? cand)))
                    manifest-marker-filenames)
              (let [ledgers-dir (bfs/path p "ledgers")]
                (and (bfs/exists? ledgers-dir)
                     (bfs/directory? ledgers-dir)
                     (some #(and (bfs/regular-file? %)
                                 (string/ends-with? (str (bfs/file-name %)) ".yaml"))
                           (bfs/list-dir ledgers-dir)))))))))

(defn discover-project-dir
  "Resolves the project directory when `--project` may be omitted.
  - Explicit `explicit-dir`: returns its canonical path when it exists (or normalized path).
  - Omitted (`nil`): resolves `<base-dir>/<default_dir>` (default `./citena`) when that directory exists and contains `.yaml` manifests; otherwise falls back to `<base-dir>` (default `.`) only when `.yaml` manifests exist directly in `<base-dir>`.
  - When `required?` is true (default) and neither contains manifests (and `has-explicit-files?` is false), returns `:fs/project-not-found`."
  ([explicit-dir]
   (discover-project-dir explicit-dir {}))
  ([explicit-dir {:keys [base-dir default-dir required? has-explicit-files?]
                  :or {base-dir "." required? true has-explicit-files? false}}]
   (try
     (let [default-sub (or default-dir (:default_dir (defaults/section :project)) "citena")
           base-path (bfs/absolutize (bfs/path (str base-dir)))]
       (cond
         (some? explicit-dir)
         (let [p (bfs/absolutize (bfs/path (str explicit-dir)))]
           (cond
             (and (bfs/exists? p) (bfs/directory? p))
             (result/ok (str (bfs/real-path p)))

             (bfs/exists? p)
             (result/err :fs/invalid-project-dir
                         (str "Project path is not a directory: " explicit-dir))

             :else
             (result/ok (str (bfs/normalize p)))))

         :else
         (let [citena-dir (bfs/path base-path default-sub)]
           (cond
             (dir-has-manifests? citena-dir)
             (result/ok (str (bfs/real-path citena-dir)))

             (dir-has-manifests? base-path)
             (result/ok (str (bfs/real-path base-path)))

             (or (not required?) has-explicit-files?)
             (result/ok (if (bfs/exists? base-path)
                          (str (bfs/real-path base-path))
                          (str (bfs/normalize base-path))))

             :else
             (result/err :fs/project-not-found
                         (str "No citena project found: expected ./" default-sub
                              "/ or .yaml manifests in " base-dir
                              " (pass --project DIR to specify explicitly)"))))))
     (catch IOException ex
       (result/err :fs/io-error
                   (str "Failed to resolve project directory: " (.getMessage ex)))))))

(defn load-project-dir
  "Single-call shell loader that discovers `project-dir` (or `./citena/` when
  omitted), reads `.yaml` manifests into the unified `:raw-files` pipeline,
  validates the project via pure `citena.api/load-project`, and opens any
  explicit `:source` mounts into a 1-arg `:source-store`.

  Returns a `citena.result` holding:
  `{:project loaded-project :source-store source-store :source-inventory inventory :project-dir canonical-dir :raw-project raw-project}`."
  ([]
   (load-project-dir nil {}))
  ([project-dir]
   (load-project-dir project-dir {}))
  ([project-dir {:keys [base-dir default-dir config sources citations document ledgers lock watch
                        source allow-store-root include-inventory?]
                 :as opts}]
   (let [has-explicit-files? (boolean (or config sources citations document (seq ledgers) lock watch))
         file-opts {:config config
                    :sources sources
                    :citations citations
                    :document document
                    :ledgers ledgers
                    :lock lock
                    :watch watch}
         api-opts (select-keys opts [:defaults :frontend :frontends :leaf-handlers :extension-keys
                                     :known-refs :ledger-detail-schemas :parsers :registry
                                     :strict? :as-of])]
     (result/let-ok [_ (if-let [fe (:frontend opts)]
                         (frontend/lookup-frontend (frontend/resolve-frontends opts) fe)
                         (result/ok nil))
                     canonical-dir (discover-project-dir project-dir
                                                         {:base-dir (or base-dir ".")
                                                          :default-dir default-dir
                                                          :required? true
                                                          :has-explicit-files? has-explicit-files?})
                     raw-project (read-project-dir canonical-dir file-opts)
                     loaded (api/load-project raw-project api-opts)
                     :let [want-inv? (and (boolean include-inventory?)
                                          (or (contains? (:raw-files raw-project) "watch.yaml")
                                              (boolean (seq (:watch loaded)))))
                           snaps-dir (or (get-in loaded [:config :project :snapshots_dir])
                                         (:snapshots_dir (defaults/section :project))
                                         "snapshots")
                           max-bytes (get-in loaded [:config :limits :max_file_bytes])]
                     explicit-res
                     (if (seq source)
                       (sources/open-source-store source
                                                  {:allowed-store-roots allow-store-root
                                                   :max-file-bytes max-bytes
                                                   :include-inventory? want-inv?})
                       (result/ok {:source-store nil :inventory {}}))
                     snap-res
                     (sources/open-snapshot-store canonical-dir
                                                  {:sources-map (:sources loaded)
                                                   :snapshots-dir snaps-dir
                                                   :allowed-store-roots allow-store-root
                                                   :max-file-bytes max-bytes
                                                   :include-inventory? want-inv?})]
       (result/ok {:project loaded
                   :raw-project raw-project
                   :source-store (sources/compose-source-stores (:source-store explicit-res)
                                                                (:source-store snap-res))
                   :source-inventory (merge (:inventory snap-res) (:inventory explicit-res))
                   :project-dir canonical-dir})))))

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
