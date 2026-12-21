(ns citena.shell.synth-cmd
  "Hardened out-of-band external synthesizer runner executing strictly via
  `clojure.java.process/start` argv vectors (never `sh -c`), scrubbing the
  environment to an explicit allowlist, and enforcing timeout and stdout byte
  limits from `resources/citena/defaults.yaml`."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.shell.proc :as shell-proc]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.java.process :as proc]
   [clojure.string :as string])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)))

(def default-env-allowlist
  "Explicit environment variable names forwarded to external synthesizer commands."
  shell-proc/default-env-allowlist)

(defn validate-argv
  "Validates that `argv` is a non-empty vector of strings without NUL bytes."
  [argv]
  (shell-proc/validate-argv argv {:error-code :synth/invalid-command
                                  :label "Synthesizer command"}))

(defn load-user-synth-cmd
  "Reads an optional user-level synthesizer argv vector from
  `$XDG_CONFIG_HOME/citena/config.yaml` (or `~/.config/citena/config.yaml`).
  Never reads command specifications from project manifests."
  ([]
   (when-let [cfg (shell-proc/load-user-config)]
     (let [cmd (get-in cfg [:synthesis :cmd])]
       (when (sequential? cmd)
         (vec cmd)))))
  ([cfg-path]
   (when-let [cfg (shell-proc/load-user-config cfg-path)]
     (let [cmd (get-in cfg [:synthesis :cmd])]
       (when (sequential? cmd)
         (vec cmd))))))

(defn make-runner
  "Creates a pure-interface synthesizer runner function
  `(fn [{:keys [node-id inputs prompt model params]}] ...)` invoking `argv`
  strictly through `clojure.java.process/start` with scrubbed environment,
  timeout, and stdout byte caps."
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
         scrubbed-env (shell-proc/scrub-env env-allowlist env-map)]
     (fn [payload]
       (result/bind
        (validate-argv argv)
        (fn [cmd-vec]
          (let [input-bytes (.getBytes (json/generate-string payload) StandardCharsets/UTF_8)
                proc-ref (volatile! nil)
                futures-ref (volatile! [])
                finished-ok? (volatile! false)]
            (try
              (let [^Process proc (apply proc/start {:clear-env true :env scrubbed-env} cmd-vec)
                    _ (vreset! proc-ref proc)
                    stdout-exceeded (volatile! false)
                    stdout-f (future
                               (try
                                 (shell-proc/read-bounded-drain (proc/stdout proc)
                                                                eff-max-stdout
                                                                (fn []
                                                                  (vreset! stdout-exceeded true)
                                                                  (shell-proc/destroy-process-tree! proc)))
                                 (catch IOException _
                                   {:bytes (byte-array 0)
                                    :exceeded? @stdout-exceeded
                                    :io-error? (not @stdout-exceeded)})))
                    stderr-f (future
                               (try
                                 (shell-proc/read-bounded-drain (proc/stderr proc) 65536 nil)
                                 (catch IOException _
                                   {:bytes (byte-array 0) :exceeded? false})))
                    stdin-f (future
                              (try
                                (with-open [stdin (proc/stdin proc)]
                                  (.write stdin input-bytes)
                                  (.flush stdin))
                                (catch IOException _ nil)))
                    _ (vreset! futures-ref [stdin-f stdout-f stderr-f])
                    exit-code (deref (proc/exit-ref proc) eff-timeout-ms ::timeout)]
                (if (= ::timeout exit-code)
                  (do
                    (shell-proc/destroy-and-cancel! proc [stdin-f stdout-f stderr-f])
                    (deref (proc/exit-ref proc) 2000 nil)
                    (result/err :synth/timeout
                                (str "Synthesizer command exceeded timeout (" eff-timeout-ms " ms)")))
                  (let [stdout-res (deref stdout-f 2000 ::drain-timeout)
                        stderr-res (deref stderr-f 2000 {:bytes (byte-array 0) :exceeded? false})]
                    (future-cancel stdin-f)
                    (vreset! finished-ok? true)
                    (cond
                      (or @stdout-exceeded
                          (and (map? stdout-res) (:exceeded? stdout-res)))
                      (result/err :synth/stdout-limit-exceeded
                                  (str "Synthesizer stdout exceeded max_stdout_bytes (" eff-max-stdout ")"))

                      (= ::drain-timeout stdout-res)
                      (do
                        (shell-proc/destroy-and-cancel! proc [stdin-f stdout-f stderr-f])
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
                      (utf8/decode-strict (:bytes stdout-res)
                                          {:error-code :synth/invalid-utf8
                                           :error-prefix "Synthesizer stdout is not valid UTF-8"})))))
              (catch IOException ex
                (result/err :synth/command-failed
                            (str "Failed to start synthesizer command: " (.getMessage ex))))
              (finally
                (when-not @finished-ok?
                  (shell-proc/destroy-and-cancel! @proc-ref @futures-ref)))))))))))

(defn parse-user-config-string
  "Helper parsing user-level synthesizer config YAML strictly via `citena.yaml`."
  [yaml-str]
  (yaml/parse-string yaml-str {:key-fn keyword}))
