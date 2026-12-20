(ns citena.shell.sources
  "Thin read-only `--source ID=PATH` resolver enforcing strict path and symlink
  containment via `Path.toRealPath()` and `limits.max_file_bytes`."
  (:require
   [citena.defaults :as defaults]
   [citena.path :as path]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [clojure.string :as string])
  (:import
   (java.io ByteArrayOutputStream IOException)
   (java.nio.file Files FileVisitResult LinkOption NoSuchFileException Path SimpleFileVisitor)
   (java.nio.file.attribute BasicFileAttributes)
   (java.security MessageDigest)
   (java.util HexFormat)))

(def ^:private no-links
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private empty-links
  (into-array LinkOption []))

(def ^:private hex-format
  (HexFormat/of))

(def ^:private nix-store-path
  (Path/of "/nix/store" (into-array String [])))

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

(defn- canonical-dir-path
  [raw-path err-code label]
  (try
    (let [p (.toRealPath (Path/of ^String raw-path (into-array String [])) empty-links)]
      (if (Files/isDirectory p empty-links)
        (result/ok p)
        (result/err err-code (str label " is not a directory: " raw-path))))
    (catch NoSuchFileException _
      (result/err err-code (str label " does not exist: " raw-path)))
    (catch IOException ex
      (result/err err-code (str "Failed to resolve " label " " raw-path ": " (.getMessage ex))))))

(defn- nix-store-subpath?
  [^Path path]
  (and (.startsWith path nix-store-path)
       (> (.getNameCount path) (.getNameCount nix-store-path))))

(defn- resolve-allowed-store-roots
  [declared-roots]
  (result/collect
   (map (fn [raw]
          (result/bind
           (canonical-dir-path raw :sources/invalid-store-root "Allowed Nix store root")
           (fn [^Path p]
             (if (nix-store-subpath? p)
               (result/ok p)
               (result/err :sources/invalid-store-root
                           (str "Allowed store root must be a specific derivation path under /nix/store (not bare /nix/store): " raw))))))
        (or declared-roots []))))

(defn- enclosing-nix-store-root
  [^Path canonical-root]
  (when (nix-store-subpath? canonical-root)
    (.resolve nix-store-path (.getName canonical-root (.getNameCount nix-store-path)))))

(defn- allowed-real-target?
  [^Path real-target ^Path canonical-root allowed-store-roots]
  (or (.startsWith real-target canonical-root)
      (boolean (some #(.startsWith real-target ^Path %) allowed-store-roots))))

(defn- check-symlink-target
  [^Path p ^Path canonical-root allowed-store-roots rel-path]
  (try
    (let [real (.toRealPath p empty-links)]
      (if (allowed-real-target? real canonical-root allowed-store-roots)
        (result/ok real)
        (result/err :sources/symlink-escape
                    (str "Symlink target escapes source root: " rel-path))))
    (catch NoSuchFileException _
      (let [link-target (.normalize (.resolve (.getParent p) (Files/readSymbolicLink p)))]
        (if (allowed-real-target? link-target canonical-root allowed-store-roots)
          (result/ok nil)
          (result/err :sources/symlink-escape
                      (str "Symlink target escapes source root: " rel-path)))))
    (catch IOException ex
      (result/err :sources/io-error
                  (str "Failed to inspect source path " rel-path ": " (.getMessage ex))))))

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
     (let [segments (string/split norm-rel #"/+")]
       (loop [cur canonical-root
              remaining segments]
         (if-let [seg (first remaining)]
           (let [nxt (.resolve cur ^String seg)
                 norm-nxt (.normalize nxt)]
             (cond
               (not (allowed-real-target? norm-nxt canonical-root allowed-store-roots))
               (result/err :sources/path-escape
                           (str "Resolved source path escapes root: " rel-path))

               (Files/isSymbolicLink nxt)
               (let [sym-res (check-symlink-target nxt canonical-root allowed-store-roots rel-path)]
                 (cond
                   (result/err? sym-res) sym-res
                   (nil? (:value sym-res)) (result/ok nil)
                   :else (recur (:value sym-res) (rest remaining))))

               (not (Files/exists nxt no-links))
               (result/ok nil)

               :else
               (recur nxt (rest remaining))))
           (try
             (let [real (.toRealPath cur empty-links)]
               (if (allowed-real-target? real canonical-root allowed-store-roots)
                 (result/ok real)
                 (result/err :sources/symlink-escape
                             (str "Symlink target escapes source root: " rel-path))))
             (catch NoSuchFileException _
               (result/ok nil))
             (catch IOException ex
               (result/err :sources/io-error
                           (str "Failed to inspect source path " rel-path ": " (.getMessage ex)))))))))))

(defn- read-bounded-file-bytes
  [^Path path max-bytes rel-path]
  (with-open [in (Files/newInputStream path (into-array java.nio.file.OpenOption []))]
    (let [out (ByteArrayOutputStream.)
          buf (byte-array 8192)
          cap (long max-bytes)]
      (loop [total 0]
        (let [n (.read in buf)]
          (cond
            (neg? n)
            (result/ok (.toByteArray out))

            (> (+ total (long n)) cap)
            (result/err :sources/file-too-large
                        (str "Source file exceeds max_file_bytes (" cap "): " rel-path))

            :else
            (do
              (.write out buf 0 n)
              (recur (+ total (long n))))))))))

(defn- streaming-sha256-file
  [^Path path max-bytes]
  (with-open [in (Files/newInputStream path (into-array java.nio.file.OpenOption []))]
    (let [digest (MessageDigest/getInstance "SHA-256")
          buf (byte-array 8192)
          cap (long max-bytes)]
      (loop [total 0]
        (let [n (.read in buf)]
          (cond
            (neg? n)
            (str "sha256:" (.formatHex ^HexFormat hex-format (.digest digest)))

            (> (+ total (long n)) cap)
            nil

            :else
            (do
              (.update digest buf 0 n)
              (recur (+ total (long n))))))))))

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
       (let [effective-allowed (cond-> (vec allowed-store-roots)
                                 (enclosing-nix-store-root root)
                                 (conj (enclosing-nix-store-root root)))]
         (result/bind
          (resolve-contained-path root effective-allowed rel-path)
          (fn [^Path real-path]
            (cond
              (nil? real-path) (result/ok nil)
              (not (Files/isRegularFile real-path empty-links)) (result/ok nil)
              :else
              (try
                (read-bounded-file-bytes real-path max-bytes rel-path)
                (catch IOException ex
                  (result/err :sources/io-error
                              (str "Failed to read source file " rel-path ": " (.getMessage ex)))))))))
       (result/ok nil)))))

(defn- collect-root-inventory
  [^Path canonical-root allowed-store-roots max-bytes]
  (let [effective-allowed (cond-> (vec allowed-store-roots)
                            (enclosing-nix-store-root canonical-root)
                            (conj (enclosing-nix-store-root canonical-root)))
        files (volatile! (sorted-map))
        escape-err (volatile! nil)
        visitor (proxy [SimpleFileVisitor] []
                  (visitFile [^Path file ^BasicFileAttributes _attrs]
                    (let [rel (string/replace (str (.relativize canonical-root file)) "\\" "/")]
                      (try
                        (let [real (.toRealPath file empty-links)]
                          (if-not (allowed-real-target? real canonical-root effective-allowed)
                            (do
                              (vreset! escape-err
                                       (result/error :sources/symlink-escape
                                                     (str "Symlink escapes source root: " rel)))
                              FileVisitResult/TERMINATE)
                            (do
                              (when (Files/isRegularFile real empty-links)
                                (when-let [sha (streaming-sha256-file real max-bytes)]
                                  (vswap! files assoc rel sha)))
                              FileVisitResult/CONTINUE)))
                        (catch NoSuchFileException _
                          FileVisitResult/CONTINUE)
                        (catch IOException ex
                          (vreset! escape-err
                                   (result/error :sources/io-error
                                                 (str "Failed to inventory source file " rel ": " (.getMessage ex))))
                          FileVisitResult/TERMINATE))))
                  (preVisitDirectory [^Path dir ^BasicFileAttributes _attrs]
                    (if (= dir canonical-root)
                      FileVisitResult/CONTINUE
                      (try
                        (let [real (.toRealPath dir empty-links)]
                          (if (allowed-real-target? real canonical-root effective-allowed)
                            FileVisitResult/CONTINUE
                            (do
                              (vreset! escape-err
                                       (result/error :sources/symlink-escape
                                                     (str "Directory symlink escapes source root: "
                                                          (.relativize canonical-root dir))))
                              FileVisitResult/TERMINATE)))
                        (catch IOException _
                          FileVisitResult/SKIP_SUBTREE)))))]
    (try
      (Files/walkFileTree canonical-root visitor)
      (if-let [err @escape-err]
        (result/errors [err])
        (result/ok @files))
      (catch IOException ex
        (result/err :sources/io-error
                    (str "Failed to walk source directory " canonical-root ": " (.getMessage ex)))))))

(defn open-source-store
  "Resolves `--source ID=PATH` specs (and optional `:allowed-store-roots`) into
  a read-only `:source-store` adapter (supporting both 2-arg and 3-arg calls)
  and optional streaming SHA-256 `:inventory` map for `:watch` gap checks.

  Containment violations thrown through the `:source-store` callback carry
  `:citena/containment-error` in `ex-data` so `citena.api` and `citena.cli`
  always report exit code `2` rather than misclassifying attacks as
  `:missing-file`."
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
                     (canonical-dir-path raw-path :sources/invalid-root (str "Source root for " sid))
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
                   (let [store-fn (fn
                                    ([sid rel-path]
                                     (let [res (read-source-bytes roots store-roots sid rel-path
                                                                  {:max-file-bytes max-bytes})]
                                       (if (result/ok? res)
                                         (:value res)
                                         (throw (ex-info (-> res :errors first :message)
                                                         {:citena/containment-error (first (:errors res))})))))
                                    ([sid rel-path _overlay]
                                     (let [res (read-source-bytes roots store-roots sid rel-path
                                                                  {:max-file-bytes max-bytes})]
                                       (if (result/ok? res)
                                         (:value res)
                                         (throw (ex-info (-> res :errors first :message)
                                                         {:citena/containment-error (first (:errors res))}))))))]
                     {:source-store store-fn
                      :inventory (into (sorted-map) inv-pairs)
                      :roots (reduce-kv (fn [acc k ^Path v] (assoc acc k (str v)))
                                        (sorted-map)
                                        roots)
                      :allowed-store-roots (mapv str store-roots)})))))))))))))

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
                    (Path/of ^String candidate-path (into-array String []))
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
                    (if (.isAbsolute p)
                      (let [parent (.getParent p)
                            fname (.getFileName p)]
                        (if (or (nil? parent) (nil? fname))
                          (result/err :sources/invalid-path
                                      (str "Candidate path must name a file: " candidate-path))
                          (result/bind
                           (canonical-dir-path (str parent) :sources/not-found "Candidate directory")
                           (fn [^Path parent-real]
                             (let [eff-allowed (cond-> (vec store-roots)
                                                 (enclosing-nix-store-root parent-real)
                                                 (conj (enclosing-nix-store-root parent-real)))]
                               (resolve-contained-path parent-real eff-allowed (str fname)))))))
                      (result/bind
                       (canonical-dir-path "." :sources/io-error "Working directory")
                       (fn [^Path cwd-real]
                         (let [eff-allowed (cond-> (vec store-roots)
                                             (enclosing-nix-store-root cwd-real)
                                             (conj (enclosing-nix-store-root cwd-real)))]
                           (resolve-contained-path cwd-real eff-allowed candidate-path)))))]
                (result/bind
                 resolved-res
                 (fn [^Path real-path]
                   (cond
                     (nil? real-path)
                     (result/err :sources/not-found
                                 (str "Candidate file not found: " candidate-path))

                     (not (Files/isRegularFile real-path empty-links))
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
                           (fn [_] raw-bytes))))
                       (catch IOException ex
                         (result/err :sources/io-error
                                     (str "Failed to read candidate file " candidate-path ": " (.getMessage ex)))))))))))))))))
