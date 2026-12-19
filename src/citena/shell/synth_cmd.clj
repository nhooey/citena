(ns citena.shell.synth-cmd
  "Hardened out-of-band external synthesizer runner executing strictly via
  `ProcessBuilder` argv vectors (never `sh -c`), scrubbing the environment to an
  explicit allowlist, and enforcing timeout and stdout byte limits from
  `resources/citena/defaults.yaml`."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.shell.fs :as fs]
   [citena.yaml :as yaml]
   [clojure.string :as string])
  (:import
   (java.io ByteArrayOutputStream IOException InputStream)
   (java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets)
   (java.util List Map)
   (java.util.concurrent TimeUnit)))

(def default-env-allowlist
  "Explicit environment variable names forwarded to external synthesizer commands."
  ["PATH" "HOME" "LANG" "LC_ALL" "LC_CTYPE" "TMPDIR" "TZ" "USER"])

(defn validate-argv
  "Validates that `argv` is a non-empty vector of strings without NUL bytes."
  [argv]
  (cond
    (not (sequential? argv))
    (result/err :synth/invalid-command "Synthesizer command must be an argv vector")

    (empty? argv)
    (result/err :synth/invalid-command "Synthesizer command argv must not be empty")

    :else
    (let [v (vec argv)]
      (cond
        (not (every? string? v))
        (result/err :synth/invalid-command "Synthesizer argv entries must all be strings")

        (string/blank? (first v))
        (result/err :synth/invalid-command "Synthesizer executable must not be blank")

        (some #(not (neg? (.indexOf ^String % 0))) v)
        (result/err :synth/invalid-command "Synthesizer argv entries must not contain NUL bytes")

        :else
        (result/ok v)))))

(defn load-user-synth-cmd
  "Reads an optional user-level synthesizer argv vector from
  `$XDG_CONFIG_HOME/citena/config.yaml` (or `~/.config/citena/config.yaml`).
  Never reads command specifications from project manifests."
  ([]
   (let [xdg (System/getenv "XDG_CONFIG_HOME")
         home (System/getenv "HOME")
         cfg-path (cond
                    (and xdg (not (string/blank? xdg))) (str xdg "/citena/config.yaml")
                    (and home (not (string/blank? home))) (str home "/.config/citena/config.yaml")
                    :else nil)]
     (when cfg-path
       (load-user-synth-cmd cfg-path))))
  ([cfg-path]
   (when (and cfg-path (.exists (java.io.File. ^String cfg-path)))
     (let [res (fs/read-yaml-file cfg-path {:key-fn keyword})]
       (when (result/ok? res)
         (let [cmd (get-in (:value res) [:synthesis :cmd])]
           (when (sequential? cmd)
             (vec cmd))))))))

(defn- read-bounded-drain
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
            (cond
              (pos? room)
              (let [keep-n (int (min (long n) room))
                    now-exceeded? (or exceeded? (> (long n) room))]
                (.write out buf 0 keep-n)
                (when (and now-exceeded? (not exceeded?) on-exceed)
                  (on-exceed))
                (recur (+ retained keep-n) now-exceeded?))

              :else
              (do
                (when (and (not exceeded?) on-exceed)
                  (on-exceed))
                (recur retained true)))))))))

(defn- decode-utf8-strict
  [^bytes bs]
  (try
    (let [decoder (-> StandardCharsets/UTF_8
                      (.newDecoder)
                      (.onMalformedInput CodingErrorAction/REPORT)
                      (.onUnmappableCharacter CodingErrorAction/REPORT))]
      (result/ok (.toString (.decode decoder (java.nio.ByteBuffer/wrap bs)))))
    (catch CharacterCodingException ex
      (result/err :synth/invalid-utf8
                  (str "Synthesizer stdout is not valid UTF-8: " (.getMessage ex))))))

(defn- apply-env-allowlist!
  [^Map proc-env source-env allowlist]
  (.clear proc-env)
  (doseq [k allowlist]
    (when-let [v (get source-env k)]
      (.put proc-env k v))))

(defn- destroy-process-tree!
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

(defn- destroy-and-cancel!
  [^Process proc futures]
  (destroy-process-tree! proc)
  (doseq [f futures]
    (when f
      (future-cancel f))))

(defn make-runner
  "Creates a pure-interface synthesizer runner function
  `(fn [{:keys [node-id inputs prompt model params]}] ...)` invoking `argv`
  strictly through `ProcessBuilder` with scrubbed environment, timeout, and
  stdout byte caps."
  ([argv]
   (make-runner argv {}))
  ([argv {:keys [timeout-seconds timeout-ms max-stdout-bytes env-allowlist env-map]
          :or {env-allowlist default-env-allowlist}}]
   (let [synth-cfg (defaults/section :synthesis)
         eff-timeout-ms (long (or timeout-ms
                                  (* 1000 (long (or timeout-seconds
                                                    (:timeout_seconds synth-cfg)
                                                    60)))))
         eff-max-stdout (long (or max-stdout-bytes
                                  (:max_stdout_bytes synth-cfg)
                                  (:max_file_bytes (defaults/section :limits))
                                  16777216))
         eff-env (or env-map (into {} (System/getenv)))]
     (fn [payload]
       (result/bind
        (validate-argv argv)
        (fn [cmd-vec]
          (let [pb (ProcessBuilder. ^List cmd-vec)
                _ (apply-env-allowlist! (.environment pb) eff-env env-allowlist)
                input-bytes (.getBytes (json/generate-string payload) StandardCharsets/UTF_8)
                proc-ref (volatile! nil)
                futures-ref (volatile! [])
                finished-ok? (volatile! false)]
            (try
              (let [^Process proc (.start pb)
                    _ (vreset! proc-ref proc)
                    stdout-exceeded (volatile! false)
                    stdout-f (future
                               (try
                                 (read-bounded-drain (.getInputStream proc)
                                                     eff-max-stdout
                                                     (fn []
                                                       (vreset! stdout-exceeded true)
                                                       (destroy-process-tree! proc)))
                                 (catch IOException _
                                   {:bytes (byte-array 0)
                                    :exceeded? @stdout-exceeded
                                    :io-error? (not @stdout-exceeded)})))
                    stderr-f (future
                               (try
                                 (read-bounded-drain (.getErrorStream proc) 65536 nil)
                                 (catch IOException _
                                   {:bytes (byte-array 0) :exceeded? false})))
                    stdin-f (future
                              (try
                                (with-open [stdin (.getOutputStream proc)]
                                  (.write stdin input-bytes)
                                  (.flush stdin))
                                (catch IOException _ nil)))
                    _ (vreset! futures-ref [stdin-f stdout-f stderr-f])
                    finished? (.waitFor proc eff-timeout-ms TimeUnit/MILLISECONDS)]
                (if-not finished?
                  (do
                    (destroy-and-cancel! proc [stdin-f stdout-f stderr-f])
                    (.waitFor proc 2 TimeUnit/SECONDS)
                    (result/err :synth/timeout
                                (str "Synthesizer command exceeded timeout (" eff-timeout-ms " ms)")))
                  (let [stdout-res (deref stdout-f 2000 ::drain-timeout)
                        stderr-res (deref stderr-f 2000 {:bytes (byte-array 0) :exceeded? false})
                        _ (future-cancel stdin-f)
                        exit-code (.exitValue proc)]
                    (vreset! finished-ok? true)
                    (cond
                      (or @stdout-exceeded
                          (and (map? stdout-res) (:exceeded? stdout-res)))
                      (result/err :synth/stdout-limit-exceeded
                                  (str "Synthesizer stdout exceeded max_stdout_bytes (" eff-max-stdout ")"))

                      (= ::drain-timeout stdout-res)
                      (do
                        (destroy-and-cancel! proc [stdin-f stdout-f stderr-f])
                        (result/err :synth/timeout
                                    "Synthesizer stdout did not close before drain timeout"))

                      (:io-error? stdout-res)
                      (result/err :synth/io-error
                                  "Failed reading synthesizer stdout stream")

                      (not (zero? exit-code))
                      (let [err-text (string/trim (String. ^bytes (:bytes stderr-res) StandardCharsets/UTF_8))]
                        (result/err :synth/command-failed
                                    (str "Synthesizer command exited with code " exit-code
                                         (when (seq err-text) (str ": " err-text)))))

                      :else
                      (decode-utf8-strict (:bytes stdout-res))))))
              (catch IOException ex
                (result/err :synth/command-failed
                            (str "Failed to start synthesizer command: " (.getMessage ex))))
              (finally
                (when-not @finished-ok?
                  (destroy-and-cancel! @proc-ref @futures-ref)))))))))))

(defn parse-user-config-string
  "Helper parsing user-level synthesizer config YAML strictly via `citena.yaml`."
  [yaml-str]
  (yaml/parse-string yaml-str {:key-fn keyword}))
