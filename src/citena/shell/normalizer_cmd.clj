(ns citena.shell.normalizer-cmd
  "Hardened external normalizer plugin runner executing strictly via
  `clojure.java.process/start` argv vectors (never `sh -c`), reusing
  `citena.shell.proc` for environment scrubbing, argv validation, bounded
  draining, and full process-tree teardown.

  Normalizer plugin commands are resolved strictly from CLI
  `--normalizer-cmd <id>=<argv>`, Nix wrapper environment injection
  (`CITENA_NORMALIZER_<NAME>` / `CITENA_NORMALIZER_CMDS`), or user-owned
  `$XDG_CONFIG_HOME/citena/config.yaml` — never from untrusted project
  `citena.yaml` or `sources.yaml` manifests."
  (:require
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.normalizer :as normalizer]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.proc :as shell-proc]
   [citena.utf8 :as utf8]
   [clojure.java.process :as proc]
   [clojure.string :as string])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)
   (java.util Base64)))

(def protocol-version
  "External normalizer plugin stdin/stdout JSON wire protocol version."
  1)

(def ^:private bare-cmd-name-re
  #"^[a-z0-9][a-z0-9._-]*$")

(def ^:private cmd-id-re
  #"^cmd:[a-z0-9][a-z0-9._-]*$")

(defn canonicalize-normalizer-id
  "Normalizes an external command normalizer identifier (`cmd:<name>` or bare
  `<name>`) into canonical `cmd:<name>` form, rejecting `builtin:*` and
  malformed IDs with `:normalizer/invalid-command`."
  [raw-id]
  (let [s (when (or (string? raw-id) (keyword? raw-id))
            (string/trim (if (keyword? raw-id)
                           (if-let [ns-part (namespace raw-id)]
                             (str ns-part ":" (name raw-id))
                             (name raw-id))
                           raw-id)))]
    (cond
      (or (nil? s) (string/blank? s))
      (result/err :normalizer/invalid-command
                  "Normalizer plugin ID must not be blank"
                  [:normalizer])

      (string/starts-with? s "builtin:")
      (result/err :normalizer/invalid-command
                  (str "Cannot override built-in in-process normalizer with an external command: " (pr-str s))
                  [:normalizer])

      (re-matches cmd-id-re s)
      (result/ok s)

      (re-matches bare-cmd-name-re s)
      (result/ok (str "cmd:" s))

      :else
      (result/err :normalizer/invalid-command
                  (str "Invalid external normalizer ID (expected cmd:<name>): " (pr-str raw-id))
                  [:normalizer]))))

(defn validate-argv
  "Validates that `argv` is a non-empty vector of strings without NUL bytes."
  [argv]
  (shell-proc/validate-argv argv {:error-code :normalizer/invalid-command
                                  :label "Normalizer plugin command"}))

(defn parse-cli-normalizer-cmd-spec
  "Parses a CLI `--normalizer-cmd <id>=<argv>` string into `[cmd-id argv-vec]`
  wrapped in a `citena.result` envelope, honoring shell-style quoting and
  escapes without invoking a shell."
  [spec]
  (result/let-ok [[raw-id argv] (shell-proc/parse-kv-command-spec
                                 spec
                                 {:error-code :normalizer/invalid-command
                                  :flag-label "Normalizer command flag"
                                  :key-label "Normalizer command ID"
                                  :key-placeholder "id"})
                  norm-id (canonicalize-normalizer-id raw-id)]
    (result/ok [norm-id argv])))

(defn- normalize-command-entry
  [v]
  (cond
    (sequential? v) {:argv (vec v) :env-allowlist []}
    (string? v) (when-not (string/blank? v)
                  (if (bfs/exists? v)
                    {:argv [v] :env-allowlist []}
                    (let [words (shell-proc/split-command-words v {:error-code :normalizer/invalid-command
                                                                   :label "Normalizer plugin command"})]
                      (when (result/ok? words)
                        {:argv (:value words) :env-allowlist []}))))
    (map? v) (let [argv (or (:argv v) (:cmd v) (:command v)
                            (get v "argv") (get v "cmd") (get v "command"))
                   raw-env (or (:env_allowlist v) (:env-allowlist v)
                               (get v "env_allowlist") (get v "env-allowlist") [])]
               (when (sequential? argv)
                 {:argv (vec argv)
                  :env-allowlist (vec (keep #(when (and (string? %) (not (string/blank? %))) %)
                                            raw-env))}))
    :else nil))

(defn- normalize-commands-map
  [raw-map]
  (if-not (map? raw-map)
    {}
    (into {}
          (keep (fn [[k v]]
                  (let [id-res (canonicalize-normalizer-id k)]
                    (when (result/ok? id-res)
                      (when-let [entry (normalize-command-entry v)]
                        [(:value id-res) entry])))))
          raw-map)))

(defn load-user-normalizer-config
  "Reads optional user-owned normalizer plugin commands and env allowlists
  strictly from `$XDG_CONFIG_HOME/citena/config.yaml` (or explicit `cfg-path`).
  Never reads normalizer commands from project manifests."
  ([]
   (load-user-normalizer-config (shell-proc/user-config-path)))
  ([cfg-path]
   (if-let [cfg (shell-proc/load-user-config cfg-path)]
     (let [norm-sec (:normalizer cfg)
           raw-cmds (merge (when (map? (:normalizer_commands cfg)) (:normalizer_commands cfg))
                           (when (map? (:normalizer_cmds cfg)) (:normalizer_cmds cfg))
                           (when (map? (:commands norm-sec)) (:commands norm-sec))
                           (when (map? (:cmds norm-sec)) (:cmds norm-sec))
                           (when (map? (:plugins norm-sec)) (:plugins norm-sec)))
           global-env (vec (keep #(when (and (string? %) (not (string/blank? %))) %)
                                 (or (:env_allowlist norm-sec) (:env-allowlist norm-sec) [])))]
       {:commands (normalize-commands-map raw-cmds)
        :env-allowlist global-env})
     {:commands {}
      :env-allowlist []})))

(def ^:private env-var-prefix "CITENA_NORMALIZER_")
(def ^:private reserved-env-vars #{"CITENA_NORMALIZER_CMDS"})

(defn load-env-normalizer-config
  "Reads Nix wrapper-injected normalizer commands from environment variables:
  - `CITENA_NORMALIZER_<NAME>=<executable-or-argv>` (for example
    `CITENA_NORMALIZER_RS_TRAFILATURA=/nix/store/.../bin/citena-normalizer-rs-trafilatura`
    -> `cmd:rs-trafilatura`),
  - `CITENA_NORMALIZER_CMDS=<json object mapping cmd:<name> to argv vector>`.

  Accepts optional `env-map` for pure deterministic testing."
  ([]
   (load-env-normalizer-config nil))
  ([env-map]
   (let [eff-env (or env-map (into {} (System/getenv)))
         from-json (when-let [raw-json (get eff-env "CITENA_NORMALIZER_CMDS")]
                     (when-not (string/blank? raw-json)
                       (try
                         (let [parsed (json/parse-string raw-json)]
                           (when (map? parsed)
                             (normalize-commands-map parsed)))
                         (catch Exception _ nil))))
         from-vars (reduce-kv
                    (fn [acc k v]
                      (if (and (string? k)
                               (string/starts-with? k env-var-prefix)
                               (not (contains? reserved-env-vars k))
                               (string? v)
                               (not (string/blank? v)))
                        (let [suffix (-> (subs k (count env-var-prefix))
                                         string/lower-case
                                         (string/replace "_" "-"))
                              id-res (canonicalize-normalizer-id suffix)]
                          (if (result/ok? id-res)
                            (if-let [entry (normalize-command-entry v)]
                              (assoc acc (:value id-res) entry)
                              acc)
                            acc))
                        acc))
                    {}
                    eff-env)]
     {:commands (merge from-json from-vars)
      :env-allowlist []})))

(defn resolve-normalizer-command
  "Resolves the allowlisted external normalizer `{:argv :env-allowlist}` for
  `normalizer-id` strictly in precedence order:
  CLI `:normalizer-cmds` > Nix wrapper env > user-owned `$XDG_CONFIG_HOME/citena/config.yaml`.

  Fails closed with `:normalizer/untrusted-command` if `:project-defaults`
  declares normalizer commands, or `:normalizer/no-plugin` if unconfigured."
  [normalizer-id opts]
  (result/let-ok [_ (if (some? (:project-defaults opts))
                      (defaults/resolve-config (:project-defaults opts))
                      (result/ok nil))
                  norm-id (canonicalize-normalizer-id normalizer-id)]
    (let [user-cfg (cond
                     (contains? opts :user-normalizer-config) (:user-normalizer-config opts)
                     (false? (:user-config-path opts)) {:commands {} :env-allowlist []}
                     (some? (:user-config-path opts)) (load-user-normalizer-config (:user-config-path opts))
                     :else (load-user-normalizer-config))
          env-cfg (if (false? (:env-normalizers opts))
                    {:commands {} :env-allowlist []}
                    (load-env-normalizer-config (:env-map opts)))
          explicit-cmds (normalize-commands-map (:normalizer-cmds opts))
          merged-cmds (merge (:commands user-cfg)
                             (:commands env-cfg)
                             explicit-cmds)
          chosen (get merged-cmds norm-id)]
      (if (nil? chosen)
        (result/err :normalizer/no-plugin
                    (str "No allowlisted normalizer plugin configured for " (pr-str norm-id)
                         "; configure via --normalizer-cmd, Nix wrapper, or $XDG_CONFIG_HOME/citena/config.yaml")
                    [:normalizer])
        (result/map-ok
         (validate-argv (:argv chosen))
         (fn [valid-argv]
           {:normalizer_id norm-id
            :argv valid-argv
            :env-allowlist (vec (distinct (concat shell-proc/default-env-allowlist
                                                  (:env-allowlist user-cfg)
                                                  (:env-allowlist chosen)
                                                  (:env-allowlist opts))))}))))))

(defn- decode-wire-output
  [^String stdout-text]
  (let [parsed (try
                 (result/ok (json/parse-string stdout-text))
                 (catch Exception ex
                   (result/err :normalizer/invalid-json
                               (str "Normalizer plugin stdout is not valid JSON: " (.getMessage ex))
                               [:normalizer :stdout])))]
    (result/bind
     parsed
     (fn [raw]
       (if-not (map? raw)
         (result/err :normalizer/invalid-output
                     "Normalizer plugin response must be a JSON object"
                     [:normalizer :response])
         (let [decoded (schema/decode :citena/NormalizerOutput raw)
               valid (schema/validate :citena/NormalizerOutput decoded)]
           (if (result/ok? valid)
             valid
             (result/err :normalizer/invalid-output
                         (str "Normalizer plugin response failed :citena/NormalizerOutput validation: "
                              (string/join "; " (map :message (:errors valid))))
                         [:normalizer :response]))))))))

(defn build-request-payload
  "Builds and validates a `:citena/NormalizerRequest` map from `normalizer-id`,
  `media-type`, `raw-input` (`String` or `byte[]`), and optional `config` map."
  ([normalizer-id media-type raw-input]
   (build-request-payload normalizer-id media-type raw-input {}))
  ([normalizer-id media-type raw-input config]
   (let [mt (normalizer/normalize-media-type media-type)
         cfg (when (and (map? config) (seq config))
               (schema/decode :citena/NormalizerConfig config))]
     (result/let-ok [^bytes raw-bytes (utf8/->utf8-bytes raw-input)
                     :let [utf8-res (utf8/decode-strict raw-bytes)
                           payload (cond-> {:protocol_version protocol-version
                                            :media_type mt}
                                     (some? normalizer-id) (assoc :normalizer_id normalizer-id)
                                     (result/ok? utf8-res) (assoc :raw_utf8 (:value utf8-res))
                                     (result/err? utf8-res)
                                     (assoc :raw_bytes_base64 (.encodeToString (Base64/getEncoder) raw-bytes))
                                     (seq cfg) (assoc :config cfg))]]
       (result/map-error-path (schema/validate :citena/NormalizerRequest payload)
                              [:normalizer :request])))))

(defn invoke-normalizer-plugin
  "Invokes external normalizer `argv` strictly via `clojure.java.process/start`
  with scrubbed environment, canonical JSON stdin (`:citena/NormalizerRequest`),
  timeout, bounded stdout drain, and full process-tree teardown on timeout or
  `max_stdout_bytes` overflow."
  ([argv request-payload]
   (invoke-normalizer-plugin argv request-payload {}))
  ([argv request-payload {:keys [timeout-seconds timeout-ms max-stdout-bytes env-allowlist env-map]
                          :or {env-allowlist shell-proc/default-env-allowlist}}]
   (let [norm-cfg (defaults/section :normalizer)
         eff-timeout-ms (long (or timeout-ms
                                  (* 1000 (long (or timeout-seconds
                                                    (:timeout_seconds norm-cfg)
                                                    60)))))
         eff-max-stdout (long (or max-stdout-bytes
                                  (:max_stdout_bytes norm-cfg)
                                  (:max_file_bytes (defaults/section :limits))
                                  16777216))
         scrubbed-env (shell-proc/scrub-env env-allowlist env-map)]
     (result/let-ok [cmd-vec (validate-argv argv)
                     valid-req (result/map-error-path
                                (schema/validate :citena/NormalizerRequest
                                                 (schema/decode :citena/NormalizerRequest request-payload))
                                [:normalizer :request])]
       (let [^String payload-json (hash/canonical-json valid-req)
             ^bytes input-bytes (.getBytes payload-json StandardCharsets/UTF_8)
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
                             (with-open [^java.io.OutputStream stdin (proc/stdin proc)]
                               (.write stdin input-bytes)
                               (.flush stdin))
                             (catch IOException _ nil)))
                 _ (vreset! futures-ref [stdin-f stdout-f stderr-f])
                 exit-code (deref (proc/exit-ref proc) eff-timeout-ms ::timeout)]
             (if (= ::timeout exit-code)
               (do
                 (shell-proc/destroy-and-cancel! proc [stdin-f stdout-f stderr-f])
                 (deref (proc/exit-ref proc) 2000 nil)
                 (result/err :normalizer/timeout
                             (str "Normalizer plugin exceeded timeout (" eff-timeout-ms " ms)")
                             [:normalizer]))
               (let [stdout-res (deref stdout-f 2000 ::drain-timeout)
                     stderr-res (deref stderr-f 2000 {:bytes (byte-array 0) :exceeded? false})]
                 (future-cancel stdin-f)
                 (vreset! finished-ok? true)
                 (cond
                   (or @stdout-exceeded
                       (and (map? stdout-res) (:exceeded? stdout-res)))
                   (result/err :normalizer/stdout-limit-exceeded
                               (str "Normalizer plugin stdout exceeded max_stdout_bytes (" eff-max-stdout ")")
                               [:normalizer])

                   (= ::drain-timeout stdout-res)
                   (do
                     (shell-proc/destroy-and-cancel! proc [stdin-f stdout-f stderr-f])
                     (result/err :normalizer/timeout
                                 "Normalizer plugin stdout did not close before drain timeout"
                                 [:normalizer]))

                   (:io-error? stdout-res)
                   (result/err :normalizer/io-error
                               "Failed reading normalizer plugin stdout stream"
                               [:normalizer])

                   (not (zero? exit-code))
                   (let [err-text (string/trim (String. ^bytes (:bytes stderr-res) StandardCharsets/UTF_8))]
                     (result/err :normalizer/command-failed
                                 (str "Normalizer plugin exited with code " exit-code
                                      (when (seq err-text) (str ": " err-text)))
                                 [:normalizer]))

                   :else
                   (result/bind
                    (utf8/decode-strict (:bytes stdout-res)
                                        {:error-code :normalizer/invalid-utf8
                                         :error-prefix "Normalizer plugin stdout is not valid UTF-8"})
                    decode-wire-output)))))
           (catch IOException ex
             (result/err :normalizer/command-failed
                         (str "Failed to start normalizer plugin command: " (.getMessage ex))
                         [:normalizer]))
           (finally
             (when-not @finished-ok?
               (shell-proc/destroy-and-cancel! @proc-ref @futures-ref)))))))))

(defn run-normalizer-plugin
  "Builds a `:citena/NormalizerRequest` for `(normalizer-id, media-type,
  raw-bytes, config)`, invokes `argv` via `invoke-normalizer-plugin`, and
  returns the validated `:citena/NormalizerOutput` wrapped in `citena.result`."
  ([normalizer-id argv media-type raw-bytes config]
   (run-normalizer-plugin normalizer-id argv media-type raw-bytes config {}))
  ([normalizer-id argv media-type raw-bytes config opts]
   (result/let-ok [req (build-request-payload normalizer-id media-type raw-bytes config)]
     (invoke-normalizer-plugin argv req opts))))

(defrecord CmdNormalizer [id argv env-allowlist opts]
  normalizer/Normalizer
  (normalizer-id [_] id)
  (normalizer-version [_] "external")
  (supported-media-types [_] #{"*/*"})
  (normalize [_ media-type raw-bytes config]
    (run-normalizer-plugin id argv media-type raw-bytes config
                           (assoc opts :env-allowlist env-allowlist))))

(defn cmd-normalizer
  "Constructs a lazy `CmdNormalizer` record implementing
  `citena.normalizer/Normalizer` over allowlisted `argv`. Performs zero
  subprocess execution until `citena.normalizer/normalize` is called."
  ([id argv]
   (cmd-normalizer id argv {}))
  ([id argv opts]
   (let [allowlist (vec (distinct (concat shell-proc/default-env-allowlist
                                          (:env-allowlist opts))))]
     (->CmdNormalizer id (vec argv) allowlist (dissoc opts :env-allowlist)))))

(defn normalize-with-command
  "Resolves the allowlisted plugin command for `normalizer-id` from trusted
  sources (`:normalizer-cmds`, Nix wrapper env, or user config) and executes it
  against `(media-type, raw-bytes, config)`."
  ([normalizer-id media-type raw-bytes]
   (normalize-with-command normalizer-id media-type raw-bytes {} {}))
  ([normalizer-id media-type raw-bytes config opts]
   (result/let-ok [{:keys [normalizer_id argv env-allowlist]}
                   (resolve-normalizer-command normalizer-id opts)]
     (run-normalizer-plugin normalizer_id
                            argv
                            media-type
                            raw-bytes
                            config
                            (-> opts
                                (select-keys [:timeout-seconds :timeout-ms :max-stdout-bytes :env-map])
                                (assoc :env-allowlist env-allowlist))))))

(defn build-normalizer-registry
  "Builds a `{cmd-id CmdNormalizer}` map from trusted sources (user config,
  Nix wrapper env, and explicit `:normalizer-cmds`), validating every `argv`
  without spawning any subprocesses.

  Fails closed with `:normalizer/untrusted-command` if `:project-defaults`
  declares normalizer commands, or `:normalizer/invalid-command` if any
  configured `argv` is invalid."
  ([]
   (build-normalizer-registry {}))
  ([opts]
   (result/let-ok [_ (if (some? (:project-defaults opts))
                       (defaults/resolve-config (:project-defaults opts))
                       (result/ok nil))]
     (let [user-cfg (cond
                      (contains? opts :user-normalizer-config) (:user-normalizer-config opts)
                      (false? (:user-config-path opts)) {:commands {} :env-allowlist []}
                      (some? (:user-config-path opts)) (load-user-normalizer-config (:user-config-path opts))
                      :else (load-user-normalizer-config))
           env-cfg (if (false? (:env-normalizers opts))
                     {:commands {} :env-allowlist []}
                     (load-env-normalizer-config (:env-map opts)))
           explicit-cmds (normalize-commands-map (:normalizer-cmds opts))
           merged (merge (:commands user-cfg)
                         (:commands env-cfg)
                         explicit-cmds)
           run-opts (select-keys opts [:timeout-seconds :timeout-ms :max-stdout-bytes :env-map])]
       (result/map-ok
        (result/collect
         (map (fn [[norm-id {:keys [argv env-allowlist]}]]
                (result/map-ok
                 (validate-argv argv)
                 (fn [valid-argv]
                   [norm-id
                    (cmd-normalizer norm-id
                                    valid-argv
                                    (assoc run-opts
                                           :env-allowlist
                                           (concat (:env-allowlist user-cfg)
                                                   env-allowlist
                                                   (:env-allowlist opts))))])))
              (sort-by key merged)))
        #(into {} %))))))
