(ns citena.shell.proc
  "Shared hardened subprocess helpers for out-of-band external tools
  (synthesizers, external parser workers, and future capture plugins):
  strict argv validation, environment allowlist scrubbing, bounded stream
  draining, bounded line reading, process-tree teardown, and user-owned XDG
  configuration loading."
  (:require
   [babashka.fs :as bfs]
   [citena.result :as result]
   [citena.shell.fs :as fs]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.io ByteArrayOutputStream InputStream)
   (java.time Instant)))

(def default-env-allowlist
  "Explicit environment variable names forwarded to external child processes."
  ["PATH" "HOME" "LANG" "LC_ALL" "LC_CTYPE" "TMPDIR" "TZ" "USER"])

(defn scrub-env
  "Builds a scrubbed environment map containing only keys in `env-allowlist`
  present in `env-map` (defaults to `(System/getenv)`)."
  ([env-allowlist]
   (scrub-env env-allowlist nil))
  ([env-allowlist env-map]
   (let [eff-env (or env-map (into {} (System/getenv)))]
     (into {}
           (keep (fn [k]
                   (when-let [v (get eff-env k)]
                     [k v])))
           env-allowlist))))

(defn validate-argv
  "Validates that `argv` is a non-empty vector of strings without NUL bytes."
  ([argv]
   (validate-argv argv {}))
  ([argv {:keys [error-code label]
          :or {error-code :proc/invalid-command
               label "Command"}}]
   (cond
     (not (sequential? argv))
     (result/err error-code (str label " must be an argv vector"))

     (empty? argv)
     (result/err error-code (str label " argv must not be empty"))

     :else
     (let [v (vec argv)]
       (cond
         (not (every? string? v))
         (result/err error-code (str label " argv entries must all be strings"))

         (string/blank? (first v))
         (result/err error-code (str label " executable must not be blank"))

         (some #(not (neg? (.indexOf ^String % 0))) v)
         (result/err error-code (str label " argv entries must not contain NUL bytes"))

         :else
         (result/ok v))))))

(defn split-command-words
  "Tokenizes a command string into an argv vector honoring POSIX single quotes,
  double quotes, and backslash escapes without invoking a shell. Returns a
  `citena.result` failing closed on unclosed quotes or trailing escapes."
  ([cmd-str]
   (split-command-words cmd-str {}))
  ([^String cmd-str {:keys [error-code label]
                     :or {error-code :proc/invalid-command
                          label "Command"}}]
   (if-not (string? cmd-str)
     (result/err error-code (str label " must be a string"))
     (let [len (.length cmd-str)]
       (loop [idx 0
              mode :normal
              cur (StringBuilder.)
              in-tok? false
              tokens []]
         (if (>= idx len)
           (case mode
             :single (result/err error-code (str label " has an unclosed single quote"))
             :double (result/err error-code (str label " has an unclosed double quote"))
             :escape (result/err error-code (str label " ends with a dangling backslash"))
             :double-escape (result/err error-code (str label " has an unclosed double quote"))
             (result/ok (if in-tok? (conj tokens (.toString cur)) tokens)))
           (let [ch (.charAt cmd-str idx)]
             (case mode
               :normal
               (cond
                 (Character/isWhitespace ch)
                 (recur (inc idx) :normal (StringBuilder.) false
                        (if in-tok? (conj tokens (.toString cur)) tokens))

                 (= ch \')
                 (recur (inc idx) :single cur true tokens)

                 (= ch \")
                 (recur (inc idx) :double cur true tokens)

                 (= ch \\)
                 (recur (inc idx) :escape cur true tokens)

                 :else
                 (do (.append cur ch)
                     (recur (inc idx) :normal cur true tokens)))

               :escape
               (do (.append cur ch)
                   (recur (inc idx) :normal cur true tokens))

               :single
               (if (= ch \')
                 (recur (inc idx) :normal cur true tokens)
                 (do (.append cur ch)
                     (recur (inc idx) :single cur true tokens)))

               :double
               (cond
                 (= ch \")
                 (recur (inc idx) :normal cur true tokens)

                 (= ch \\)
                 (recur (inc idx) :double-escape cur true tokens)

                 :else
                 (do (.append cur ch)
                     (recur (inc idx) :double cur true tokens)))

               :double-escape
               (do
                 (when-not (contains? #{\\ \" \$ \`} ch)
                   (.append cur \\))
                 (.append cur ch)
                 (recur (inc idx) :double cur true tokens))))))))))

(defn parse-kv-command-spec
  "Parses a `<key>=<command ...>` CLI flag string using `split-command-words`
  and `validate-argv`, returning `{:ok true :value [key-str argv-vec]}`."
  [spec {:keys [error-code flag-label key-label key-placeholder]
         :or {error-code :proc/invalid-command
              flag-label "Command flag"
              key-label "Command key"
              key-placeholder "key"}}]
  (if-not (and (string? spec) (not (string/blank? spec)))
    (result/err error-code
                (str flag-label " must have the form <" key-placeholder ">=<command ...>"))
    (let [eq-idx (.indexOf ^String spec (int \=))]
      (if (or (neg? eq-idx) (zero? eq-idx) (>= (inc eq-idx) (.length ^String spec)))
        (result/err error-code
                    (str flag-label " must have the form <" key-placeholder ">=<command ...>, got: " (pr-str spec)))
        (let [k-str (string/trim (subs spec 0 eq-idx))
              cmd-str (string/trim (subs spec (inc eq-idx)))]
          (if (string/blank? k-str)
            (result/err error-code (str key-label " must not be blank"))
            (result/let-ok [argv (split-command-words cmd-str {:error-code error-code
                                                               :label flag-label})
                            valid-argv (validate-argv argv {:error-code error-code
                                                            :label flag-label})]
              (result/ok [k-str valid-argv]))))))))

(defn user-config-path
  "Returns the path to the user-owned `$XDG_CONFIG_HOME/citena/config.yaml`
  (or `~/.config/citena/config.yaml`), or nil when neither environment variable
  is set."
  ([]
   (user-config-path (System/getenv "XDG_CONFIG_HOME") (System/getenv "HOME")))
  ([xdg home]
   (cond
     (and xdg (not (string/blank? xdg))) (str xdg "/citena/config.yaml")
     (and home (not (string/blank? home))) (str home "/.config/citena/config.yaml")
     :else nil)))

(defn load-user-config
  "Reads and parses the user-owned `$XDG_CONFIG_HOME/citena/config.yaml` file
  strictly via `citena.shell.fs/read-yaml-file` with keyword keys. Returns the
  parsed map or nil if absent or invalid. Never reads project manifests."
  ([]
   (when-let [cfg-path (user-config-path)]
     (load-user-config cfg-path)))
  ([cfg-path]
   (when (and cfg-path (bfs/exists? cfg-path))
     (let [res (fs/read-yaml-file cfg-path {:key-fn keyword})]
       (when (result/ok? res)
         (:value res))))))

(defn user-cache-path
  "Returns the path to the ephemeral `$XDG_CACHE_HOME/citena/fetch-cache.yaml`
  (or `~/.cache/citena/fetch-cache.yaml`), or nil when neither environment
  variable is set."
  ([]
   (user-cache-path (System/getenv "XDG_CACHE_HOME") (System/getenv "HOME")))
  ([xdg home]
   (cond
     (and xdg (not (string/blank? xdg))) (str xdg "/citena/fetch-cache.yaml")
     (and home (not (string/blank? home))) (str home "/.cache/citena/fetch-cache.yaml")
     :else nil)))

(defn- normalize-fetch-cache-entries
  [raw-entries]
  (if-not (map? raw-entries)
    {}
    (reduce-kv (fn [acc k v]
                 (let [ek (if (keyword? k) (name k) (str k))]
                   (if (map? v)
                     (let [entry (medley/assoc-some {}
                                                    :etag (or (:etag v) (get v "etag"))
                                                    :last_modified (or (:last_modified v) (get v "last_modified"))
                                                    :fetched_at (or (:fetched_at v) (get v "fetched_at")))]
                       (if (seq entry)
                         (assoc acc ek entry)
                         acc))
                     acc)))
               {}
               raw-entries)))

(defn read-fetch-cache
  "Reads the ephemeral fetch cache at `cache-path` (defaulting to
  `$XDG_CACHE_HOME/citena/fetch-cache.yaml`), returning a `citena.result`
  holding `{:schema_version 1 :entries {key {:etag :last_modified :fetched_at}}}`.
  Returns an empty cache when the file does not yet exist."
  ([]
   (read-fetch-cache (user-cache-path)))
  ([cache-path]
   (if (or (nil? cache-path) (string/blank? (str cache-path)) (not (bfs/exists? cache-path)))
     (result/ok {:schema_version 1 :entries {}})
     (result/map-ok
      (fs/read-yaml-file cache-path {:key-fn identity})
      (fn [doc]
        {:schema_version 1
         :entries (normalize-fetch-cache-entries (when (map? doc) (get doc "entries")))})))))

(defn write-fetch-cache!
  "Atomically writes `cache-map` (`{:schema_version 1 :entries {...}}`) to
  `cache-path` (defaulting to `$XDG_CACHE_HOME/citena/fetch-cache.yaml`)."
  ([cache-map]
   (write-fetch-cache! (user-cache-path) cache-map))
  ([cache-path cache-map]
   (if (or (nil? cache-path) (string/blank? (str cache-path)))
     (result/err :cache/missing-path "Cannot determine fetch-cache.yaml path")
     (let [p (bfs/path (str cache-path))
           parent-dir (or (some-> (bfs/parent p) str) ".")
           filename (bfs/file-name p)
           normalized {:schema_version 1
                       :entries (into (sorted-map)
                                      (normalize-fetch-cache-entries (:entries cache-map)))}]
       (result/bind
        (yaml/emit-string normalized)
        (fn [yaml-str]
          (result/map-ok
           (fs/write-outputs-atomically! parent-dir {filename yaml-str})
           (fn [_]
             {:path (str p) :cache normalized}))))))))

(defn update-fetch-cache-entry!
  "Merges non-nil `{:etag :last_modified :fetched_at}` into `cache-key` inside
  `cache-path` (defaulting to `$XDG_CACHE_HOME/citena/fetch-cache.yaml`) and
  writes atomically. Defaults `:fetched_at` to the current UTC ISO-8601 instant
  when omitted."
  ([cache-key entry]
   (update-fetch-cache-entry! (user-cache-path) cache-key entry))
  ([cache-path cache-key entry]
   (if (or (nil? cache-path) (string/blank? (str cache-path)) (string/blank? (str cache-key)))
     (result/ok nil)
     (result/bind
      (read-fetch-cache cache-path)
      (fn [cache]
        (let [existing (get-in cache [:entries (str cache-key)] {})
              updated-entry (medley/assoc-some existing
                                               :etag (:etag entry)
                                               :last_modified (:last_modified entry)
                                               :fetched_at (or (:fetched_at entry)
                                                               (str (Instant/now))))]
          (write-fetch-cache! cache-path
                              (assoc-in cache [:entries (str cache-key)] updated-entry))))))))

(defn read-bounded-drain
  "Drains `in` completely to EOF while retaining at most `max-bytes` bytes.
  Invokes `on-exceed` once when output first exceeds `max-bytes`, preventing
  pipe deadlocks and allowing immediate termination on stdout overflow."
  [^InputStream in max-bytes on-exceed]
  (let [out (ByteArrayOutputStream.)
        buf (byte-array 8192)
        cap (long max-bytes)]
    (loop [retained 0
           exceeded? false]
      (let [n (.read in buf)]
        (if (neg? n)
          {:bytes (.toByteArray out)
           :exceeded? exceeded?}
          (let [room (- cap retained)]
            (if (pos? room)
              (let [keep-n (int (min (long n) room))
                    now-exceeded? (or exceeded? (> (long n) room))]
                (.write out buf 0 keep-n)
                (when (and now-exceeded? (not exceeded?) on-exceed)
                  (on-exceed))
                (recur (+ retained keep-n) now-exceeded?))
              (do
                (when (and (not exceeded?) on-exceed)
                  (on-exceed))
                (recur retained true)))))))))

(defn read-bounded-line
  "Reads a single newline-delimited frame from `in` without buffering more than
  `max-bytes` bytes in memory (never using unbounded `BufferedReader/.readLine`).

  Strips a trailing `\\r` before `\\n`. Returns:
  - `{:status :ok :bytes byte[]}` when a line (or non-empty trailing frame before EOF) is read within `max-bytes`
  - `{:status :eof}` when EOF is reached before any bytes are read
  - `{:status :exceeded}` immediately if the line exceeds `max-bytes`."
  [^InputStream in max-bytes]
  (let [out (ByteArrayOutputStream.)
        cap (long max-bytes)]
    (loop [count-bytes 0]
      (let [b (.read in)]
        (cond
          (neg? b)
          (if (zero? count-bytes)
            {:status :eof}
            {:status :ok :bytes (.toByteArray out)})

          (== b 0x0A)
          (let [bs (.toByteArray out)
                len (alength bs)
                trimmed (if (and (pos? len) (== (aget bs (dec len)) 0x0D))
                          (java.util.Arrays/copyOf bs (dec len))
                          bs)]
            {:status :ok :bytes trimmed})

          (>= count-bytes cap)
          {:status :exceeded}

          :else
          (do
            (.write out b)
            (recur (inc count-bytes))))))))

(defn destroy-process-tree!
  "Forcibly destroys `proc` and all of its descendant OS processes."
  [^Process proc]
  (when proc
    (try
      (doseq [^java.lang.ProcessHandle child (.toList (.descendants proc))]
        (try
          (.destroyForcibly child)
          (catch Exception _ nil)))
      (catch Exception _ nil))
    (try
      (.destroyForcibly proc)
      (catch Exception _ nil))))

(defn destroy-and-cancel!
  "Forcibly destroys `proc` and its process tree, then cancels all `futures`."
  [^Process proc futures]
  (destroy-process-tree! proc)
  (doseq [f futures]
    (when f
      (future-cancel f))))
