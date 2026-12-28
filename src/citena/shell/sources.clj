(ns citena.shell.sources
  "Thin read-only `--source ID=PATH` resolver enforcing strict path and symlink
  containment via `babashka.fs/real-path` and `limits.max_file_bytes`."
  (:require
   [babashka.fs :as bfs]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.path :as path]
   [citena.result :as result]
   [citena.shell.containment :as containment]
   [citena.utf8 :as utf8]
   [clojure.string :as string])
  (:import
   (java.io IOException)
   (java.nio.file NoSuchFileException Path)
   (java.security MessageDigest)))

(def ^:private ^Path nix-store-path
  (bfs/path "/nix/store"))

(defn parse-source-specs
  "Parses `--source ID=PATH` strings into an ordered map `{source-id raw-path}`."
  [specs]
  (reduce
   (fn [acc raw]
     (result/bind
      acc
      (fn [parsed]
        (if-not (string? raw)
          (result/err :sources/invalid-spec
                      (str "Source spec must be ID=PATH string, got " (pr-str raw)))
          (let [eq-idx (.indexOf ^String raw "=")]
            (if (neg? eq-idx)
              (result/err :sources/invalid-spec
                          (str "Source spec must use ID=PATH format: " raw))
              (let [sid (subs raw 0 eq-idx)
                    p (subs raw (inc eq-idx))]
                (cond
                  (string/blank? sid)
                  (result/err :sources/invalid-spec
                              (str "Source ID must not be blank: " raw))

                  (string/blank? p)
                  (result/err :sources/invalid-spec
                              (str "Source path must not be blank: " raw))

                  (contains? parsed sid)
                  (result/err :sources/duplicate-id
                              (str "Duplicate --source ID: " sid))

                  :else
                  (result/ok (assoc parsed sid p))))))))))
   (result/ok (array-map))
   (or specs [])))

(defn validate-relative-path
  "Validates a relative citation/manifest source path, rejecting blank strings,
  NUL bytes, CR/LF control characters, leading slashes, Windows drive prefixes,
  and `..` traversal segments."
  [raw-path]
  (path/normalize-relative-path raw-path
                                {:invalid-code :sources/invalid-path
                                 :escape-code :sources/path-escape
                                 :label "Source path"
                                 :reject-directory-suffix? false}))

(defn- nix-store-subpath?
  [^Path path]
  (and (bfs/starts-with? path nix-store-path)
       (> (.getNameCount path) (.getNameCount nix-store-path))))

(defn- resolve-allowed-store-roots
  [declared-roots]
  (result/collect
   (map (fn [raw]
          (result/bind
           (containment/canonical-dir raw :sources/invalid-store-root "Allowed Nix store root")
           (fn [^Path p]
             (if (nix-store-subpath? p)
               (result/ok p)
               (result/err :sources/invalid-store-root
                           (str "Allowed store root must be a specific derivation path under /nix/store (not bare /nix/store): " raw))))))
        (or declared-roots []))))

(defn- enclosing-nix-store-root
  [^Path canonical-root]
  (when (nix-store-subpath? canonical-root)
    (bfs/path nix-store-path (.getName canonical-root (.getNameCount nix-store-path)))))

(defn- effective-allowed-roots
  [^Path root allowed-store-roots]
  (if-let [store-root (enclosing-nix-store-root root)]
    (conj (vec allowed-store-roots) store-root)
    (vec allowed-store-roots)))

(defn resolve-contained-path
  "Resolves `rel-path` strictly inside canonical directory `canonical-root`
  (or declared read-only Nix store roots for symlinks).

  Walks every path segment inside both `canonical-root` and
  `allowed-store-roots` so escaping or dangling symlinks are always rejected.

  Returns:
  - `{:ok true :value Path}` when the file exists and stays contained.
  - `{:ok true :value nil}` when the path is syntactically safe and absent.
  - `{:ok false :errors [...]}` on traversal or symlink escape."
  [^Path canonical-root allowed-store-roots rel-path]
  (result/bind
   (validate-relative-path rel-path)
   (fn [norm-rel]
     (containment/walk-contained-segments
      canonical-root allowed-store-roots norm-rel
      {:raw-rel rel-path
       :must-exist? true
       :escape-code :sources/path-escape
       :escape-msg (str "Resolved source path escapes root: " rel-path)
       :symlink-code :sources/symlink-escape
       :symlink-msg (str "Symlink target escapes source root: " rel-path)
       :io-code :sources/io-error
       :io-prefix "Failed to inspect source path "}))))

(defn- read-bounded-file-bytes
  [^Path path max-bytes rel-path]
  (containment/read-bounded-bytes
   path max-bytes :sources/file-too-large
   #(str "Source file exceeds max_file_bytes (" % "): " rel-path)))

(defn- streaming-sha256-file
  [^Path path max-bytes]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (containment/stream-bounded-file
     path
     max-bytes
     {:on-chunk (fn [^bytes buf ^long n] (.update digest buf 0 (int n)))
      :on-complete (fn [] (hash/format-sha256-digest (.digest digest)))
      :on-exceed (constantly nil)})))

(defn read-source-bytes
  "Reads UTF-8 source bytes for `(source-id, rel-path)` under strict path,
  symlink, and bounded `limits.max_file_bytes` checks, returning a
  `citena.result` holding `byte[]` or `nil` when absent."
  ([roots allowed-store-roots source-id rel-path]
   (read-source-bytes roots allowed-store-roots source-id rel-path {}))
  ([roots allowed-store-roots source-id rel-path opts]
   (let [max-bytes (long (or (:max-file-bytes opts)
                             (:max_file_bytes (defaults/section :limits))))]
     (if-let [^Path root (when (some? rel-path) (get roots source-id))]
       (result/bind
        (resolve-contained-path root (effective-allowed-roots root allowed-store-roots) rel-path)
        (fn [^Path real-path]
          (cond
            (nil? real-path) (result/ok nil)
            (not (bfs/regular-file? real-path)) (result/ok nil)
            :else
            (try
              (read-bounded-file-bytes real-path max-bytes rel-path)
              (catch IOException ex
                (result/err :sources/io-error
                            (str "Failed to read source file " rel-path ": " (.getMessage ex))))))))
       (result/ok nil)))))

(defn- collect-root-inventory
  [^Path canonical-root allowed-store-roots max-bytes]
  (let [effective-allowed (effective-allowed-roots canonical-root allowed-store-roots)
        files (volatile! (sorted-map))
        escape-err (volatile! nil)]
    (try
      (bfs/walk-file-tree
       canonical-root
       {:pre-visit-dir
        (fn [^Path dir _attrs]
          (if (= dir canonical-root)
            :continue
            (try
              (let [real (bfs/real-path dir)]
                (if (containment/allowed-target? real canonical-root effective-allowed)
                  :continue
                  (do
                    (vreset! escape-err
                             (result/error :sources/symlink-escape
                                           (str "Directory symlink escapes source root: "
                                                (bfs/relativize canonical-root dir))))
                    :terminate)))
              (catch IOException _
                :skip-subtree))))
        :visit-file
        (fn [^Path file _attrs]
          (let [rel (string/replace (str (bfs/relativize canonical-root file)) "\\" "/")]
            (try
              (let [real (bfs/real-path file)]
                (if-not (containment/allowed-target? real canonical-root effective-allowed)
                  (do
                    (vreset! escape-err
                             (result/error :sources/symlink-escape
                                           (str "Symlink escapes source root: " rel)))
                    :terminate)
                  (do
                    (when (bfs/regular-file? real)
                      (when-let [sha (streaming-sha256-file real max-bytes)]
                        (vswap! files assoc rel sha)))
                    :continue)))
              (catch NoSuchFileException _
                :continue)
              (catch IOException ex
                (vreset! escape-err
                         (result/error :sources/io-error
                                       (str "Failed to inventory source file " rel ": " (.getMessage ex))))
                :terminate))))
        :post-visit-dir (fn [_dir ex] (when ex (throw ex)) :continue)
        :visit-file-failed (fn [_file ex] (throw ex))})
      (if-let [err @escape-err]
        (result/errors [err])
        (result/ok @files))
      (catch IOException ex
        (result/err :sources/io-error
                    (str "Failed to walk source directory " canonical-root ": " (.getMessage ex)))))))

(defn open-source-store
  "Resolves `--source ID=PATH` specs (and optional `:allowed-store-roots`) into
  a read-only 1-arg `:source-store` function `(fn [{:keys [source-id path overlay]}])`
  and optional streaming SHA-256 `:inventory` map for `:watch` gap checks.

  Containment violations thrown through the `:source-store` callback carry
  `:citena/containment-error` in `ex-data` so `citena.api` and `citena.cli`
  always report exit code `2` rather than misclassifying attacks as
  `:missing_file`."
  ([source-specs]
   (open-source-store source-specs {}))
  ([source-specs {:keys [allowed-store-roots max-file-bytes include-inventory?]
                  :or {include-inventory? false}}]
   (let [max-bytes (long (or max-file-bytes
                             (:max_file_bytes (defaults/section :limits))))
         specs-res (if (map? source-specs)
                     (result/ok source-specs)
                     (parse-source-specs source-specs))]
     (result/bind
      specs-res
      (fn [spec-map]
        (result/bind
         (resolve-allowed-store-roots allowed-store-roots)
         (fn [store-roots]
           (result/bind
            (result/collect
             (map (fn [[sid raw-path]]
                    (result/map-ok
                     (containment/canonical-dir raw-path :sources/invalid-root (str "Source root for " sid))
                     (fn [canonical] [sid canonical])))
                  spec-map))
            (fn [pairs]
              (let [roots (into (array-map) pairs)
                    inv-res (if include-inventory?
                              (result/collect
                               (map (fn [[sid canonical]]
                                      (result/map-ok
                                       (collect-root-inventory canonical store-roots max-bytes)
                                       (fn [m] [sid m])))
                                    pairs))
                              (result/ok []))]
                (result/map-ok
                 inv-res
                 (fn [inv-pairs]
                   (let [store-fn (fn [{:keys [source-id path]}]
                                    (let [res (read-source-bytes roots store-roots source-id path
                                                                 {:max-file-bytes max-bytes})]
                                      (if (result/ok? res)
                                        (:value res)
                                        (throw (ex-info (-> res :errors first :message)
                                                        {:citena/containment-error (first (:errors res))})))))]
                     {:source-store store-fn
                      :inventory (into (sorted-map) inv-pairs)
                      :roots (into (sorted-map) (update-vals roots str))
                      :allowed-store-roots (mapv str store-roots)})))))))))))))

(defn compose-source-stores
  "Composes zero or more 1-arg `:source-store` functions in precedence order
  via `some-fn` (returning `nil` when none are provided)."
  [& stores]
  (let [non-nil (vec (remove nil? stores))]
    (case (count non-nil)
      0 nil
      1 (first non-nil)
      (apply some-fn non-nil))))

(defn snapshot-rel-path
  "Computes the relative path inside `citena/snapshots/` for a snapshot-backed
  source: uses `snapshot.path` when declared, otherwise defaults to
  `<source-id>/<rel-path>`."
  [source-id path overlay sources-map]
  (let [entry (get sources-map source-id)
        snap (or (:snapshot overlay) (:snapshot entry))]
    (when (map? snap)
      (or (:path snap)
          (when-let [rp (or path
                            (:path entry)
                            (get-in entry [:witness :path])
                            (get-in overlay [:witness :path]))]
            (str source-id "/" rp))))))

(defn open-snapshot-store
  "Builds an auto-mounted 1-arg `:source-store` function rooted at
  `<project-dir>/<snapshots-dir>` (default `snapshots`) that resolves any source
  declaring `:snapshot` strictly inside `citena/snapshots/` via
  `resolve-contained-path` (`citena.shell.containment/walk-contained-segments`)
  and `limits.max_file_bytes`."
  ([project-dir]
   (open-snapshot-store project-dir {}))
  ([project-dir {:keys [sources-map snapshots-dir allowed-store-roots max-file-bytes include-inventory?]
                 :or {include-inventory? false}}]
   (let [max-bytes (long (or max-file-bytes
                             (:max_file_bytes (defaults/section :limits))))
         snaps-sub (or snapshots-dir
                       (:snapshots_dir (defaults/section :project))
                       "snapshots")]
     (result/let-ok [norm-sub (validate-relative-path snaps-sub)
                     store-roots (resolve-allowed-store-roots allowed-store-roots)
                     canonical-snaps
                     (let [proj-p (bfs/path (str project-dir))]
                       (if-not (and (bfs/exists? proj-p) (bfs/directory? proj-p))
                         (result/ok nil)
                         (result/bind
                          (containment/canonical-dir (str proj-p) :sources/invalid-root "Project directory")
                          (fn [^Path proj-real]
                            (let [cand (bfs/path proj-real norm-sub)]
                              (if-not (bfs/exists? cand)
                                (result/ok nil)
                                (result/bind
                                 (containment/walk-contained-segments
                                  proj-real store-roots norm-sub
                                  {:raw-rel snaps-sub
                                   :must-exist? true
                                   :escape-code :sources/path-escape
                                   :escape-msg (str "Snapshots directory escapes project root: " snaps-sub)
                                   :symlink-code :sources/symlink-escape
                                   :symlink-msg (str "Snapshots directory symlink escapes project root: " snaps-sub)
                                   :io-code :sources/io-error
                                   :io-prefix "Failed to inspect snapshots directory "})
                                 (fn [^Path real-snaps]
                                   (if (bfs/directory? real-snaps)
                                     (result/ok real-snaps)
                                     (result/err :sources/invalid-root
                                                 (str "Snapshots path is not a directory: " cand)))))))))))
                     inv (if (and include-inventory? (some? canonical-snaps) (seq sources-map))
                           (result/map-ok
                            (result/collect
                             (keep (fn [[sid entry]]
                                     (when (:snapshot entry)
                                       (let [sub-dir (bfs/path canonical-snaps sid)]
                                         (when (and (bfs/exists? sub-dir) (bfs/directory? sub-dir))
                                           (result/bind
                                            (resolve-contained-path canonical-snaps
                                                                    (effective-allowed-roots canonical-snaps store-roots)
                                                                    sid)
                                            (fn [^Path real-sub]
                                              (result/map-ok
                                               (collect-root-inventory real-sub store-roots max-bytes)
                                               (fn [m] [sid m]))))))))
                                   sources-map))
                            #(into (sorted-map) %))
                           (result/ok (sorted-map)))]
       (let [store-fn (fn [{:keys [source-id path overlay]}]
                        (when-let [snap-rel (snapshot-rel-path source-id path overlay sources-map)]
                          (let [val-res (validate-relative-path snap-rel)]
                            (when (result/err? val-res)
                              (throw (ex-info (-> val-res :errors first :message)
                                              {:citena/containment-error (first (:errors val-res))})))
                            (when (some? canonical-snaps)
                              (let [res (read-source-bytes {:snapshots canonical-snaps}
                                                           store-roots
                                                           :snapshots
                                                           snap-rel
                                                           {:max-file-bytes max-bytes})]
                                (if (result/ok? res)
                                  (:value res)
                                  (throw (ex-info (-> res :errors first :message)
                                                  {:citena/containment-error (first (:errors res))}))))))))]
         (result/ok {:source-store store-fn
                     :inventory inv
                     :snapshots-dir (when canonical-snaps (str canonical-snaps))
                     :allowed-store-roots (mapv str store-roots)}))))))

(defn read-candidate-bytes
  "Reads an offline `--candidate <file>` strictly enforcing path/symlink
  containment via `resolve-contained-path`, `limits.max_file_bytes` via
  streaming bounded reads, and strict UTF-8 decoding.

  Relative paths are contained under the canonical working directory; absolute
  paths forbid `..` traversal segments and contain symlinks within their
  canonical parent directory (or declared `:allowed-store-roots`)."
  ([candidate-path]
   (read-candidate-bytes candidate-path {}))
  ([candidate-path {:keys [allowed-store-roots max-file-bytes]}]
   (let [max-bytes (long (or max-file-bytes
                             (:max_file_bytes (defaults/section :limits))))]
     (cond
       (or (not (string? candidate-path)) (string/blank? candidate-path))
       (result/err :sources/invalid-path "Candidate file path must not be blank")

       (or (string/includes? candidate-path "\u0000")
           (string/includes? candidate-path "\r")
           (string/includes? candidate-path "\n"))
       (result/err :sources/invalid-path
                   "Candidate file path contains forbidden control characters")

       :else
       (result/bind
        (resolve-allowed-store-roots allowed-store-roots)
        (fn [store-roots]
          (let [p (try
                    (bfs/path candidate-path)
                    (catch Exception _ nil))]
            (cond
              (nil? p)
              (result/err :sources/invalid-path
                          (str "Invalid candidate file path: " candidate-path))

              (some #(= ".." (str %)) p)
              (result/err :sources/path-escape
                          (str "Candidate file path must not contain '..' traversal: " candidate-path))

              :else
              (let [resolved-res
                    (if (bfs/absolute? p)
                      (let [parent (bfs/parent p)
                            fname (bfs/file-name p)]
                        (if (or (nil? parent) (string/blank? fname))
                          (result/err :sources/invalid-path
                                      (str "Candidate path must name a file: " candidate-path))
                          (result/bind
                           (containment/canonical-dir (str parent) :sources/not-found "Candidate directory")
                           #(resolve-contained-path % (effective-allowed-roots % store-roots) fname))))
                      (result/bind
                       (containment/canonical-dir "." :sources/io-error "Working directory")
                       #(resolve-contained-path % (effective-allowed-roots % store-roots) candidate-path)))]
                (result/bind
                 resolved-res
                 (fn [^Path real-path]
                   (cond
                     (nil? real-path)
                     (result/err :sources/not-found
                                 (str "Candidate file not found: " candidate-path))

                     (not (bfs/regular-file? real-path))
                     (result/err :sources/io-error
                                 (str "Candidate path is not a regular file: " candidate-path))

                     :else
                     (try
                       (result/bind
                        (read-bounded-file-bytes real-path max-bytes candidate-path)
                        (fn [^bytes raw-bytes]
                          (result/map-ok
                           (utf8/decode-strict raw-bytes
                                               {:error-code :sources/invalid-utf8
                                                :error-prefix (str "Invalid UTF-8 in candidate file " candidate-path)})
                           (constantly raw-bytes))))
                       (catch IOException ex
                         (result/err :sources/io-error
                                     (str "Failed to read candidate file " candidate-path ": " (.getMessage ex)))))))))))))))))
