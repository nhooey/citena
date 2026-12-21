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
   [clojure.string :as string])
  (:import
   (java.io ByteArrayOutputStream InputStream)))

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
