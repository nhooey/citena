(ns citena.shell.capture-cmd
  "Hardened out-of-band capture and fetch plugin runner executing strictly via
  `clojure.java.process/start` argv vectors (never `sh -c`), reusing
  `citena.shell.proc` for environment scrubbing, argv validation, bounded
  draining, and full process-tree teardown.

  Capture plugin commands are resolved strictly from Nix wrappers, explicit
  CLI `--capture-cmd <provider>=<argv>` flags, or user-owned
  `$XDG_CONFIG_HOME/citena/config.yaml` — never from untrusted project
  manifests."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.emit :as emit]
   [citena.hash :as hash]
   [citena.provider :as provider]
   [citena.result :as result]
   [citena.routes :as routes]
   [citena.schema :as schema]
   [citena.schema.primitives :as prim]
   [citena.shell.fs :as fs]
   [citena.shell.proc :as shell-proc]
   [citena.shell.sources :as sources]
   [citena.snapshot :as snapshot]
   [citena.utf8 :as utf8]
   [clojure.java.process :as proc]
   [clojure.string :as string]
   [malli.core :as m]
   [malli.error :as me]
   [malli.transform :as mt]
   [medley.core :as medley])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)
   (java.util Base64)))

(def protocol-version
  "Out-of-band capture plugin stdin/stdout JSON wire protocol version."
  1)

(def ^:private wire-key-transformer
  (mt/key-transformer {:decode #(if (and (string? %) (pos? (count %))) (keyword %) %)}))

(def wire-response-schema
  "Closed Malli schema validating the capture plugin stdout JSON response."
  (m/schema
   [:and
    [:map {:closed true}
     [:not_modified {:optional true} :boolean]
     [:payload_utf8 {:optional true} :string]
     [:payload_base64 {:optional true} :string]
     [:format {:optional true} [:enum "markdown" "html" "json" "cli" "text"
                                :markdown :html :json :cli :text]]
     [:suggested_rel_path {:optional true} [:string {:min 1}]]
     [:witness {:optional true} [:map]]
     [:attestation {:optional true} [:map]]
     [:presentation_url {:optional true} [:string {:min 1}]]
     [:etag {:optional true} [:string {:min 1}]]
     [:last_modified {:optional true} [:string {:min 1}]]
     [:ancestry_status {:optional true} (prim/string-or-keyword-enum prim/ancestry-status-values)]
     [:previous_rev {:optional true} prim/vcs-rev]
     [:observed_rev {:optional true} prim/vcs-rev]]
    [:fn {:error/message "response must either have not_modified=true (without payload) or contain format, suggested_rel_path, witness, and exactly one of payload_utf8 or payload_base64"}
     (fn [m]
       (if (true? (:not_modified m))
         (and (not (contains? m :payload_utf8))
              (not (contains? m :payload_base64)))
         (and (contains? m :format)
              (contains? m :suggested_rel_path)
              (contains? m :witness)
              (not= (contains? m :payload_utf8)
                    (contains? m :payload_base64)))))]]))

(defn validate-argv
  "Validates that `argv` is a non-empty vector of strings without NUL bytes."
  [argv]
  (shell-proc/validate-argv argv {:error-code :capture/invalid-command
                                  :label "Capture plugin command"}))

(defn parse-cli-capture-cmd-spec
  "Parses a CLI `--capture-cmd <provider>=<argv>` string into
  `[provider-str argv-vec]` wrapped in a `citena.result` envelope, honoring
  shell-style quoting and escapes for paths with spaces."
  [spec]
  (shell-proc/parse-kv-command-spec spec {:error-code :capture/invalid-command
                                          :flag-label "Capture command flag"
                                          :key-label "Capture command provider"
                                          :key-placeholder "provider"}))

(defn- normalize-command-entry
  [v]
  (cond
    (sequential? v) {:argv (vec v) :env-allowlist []}
    (map? v) (let [argv (or (:argv v) (:cmd v) (:command v))]
               (when (sequential? argv)
                 {:argv (vec argv)
                  :env-allowlist (vec (keep #(when (and (string? %) (not (string/blank? %))) %)
                                            (or (:env_allowlist v) (:env-allowlist v) [])))}))
    :else nil))

(defn- normalize-commands-map
  [raw-map]
  (if-not (map? raw-map)
    {}
    (into {}
          (keep (fn [[k v]]
                  (when-let [entry (normalize-command-entry v)]
                    [(if (keyword? k) (name k) (str k)) entry])))
          raw-map)))

(defn load-user-capture-config
  "Reads optional user-owned capture plugin commands and auth/secret env
  allowlists strictly from `$XDG_CONFIG_HOME/citena/config.yaml` (or explicit
  `cfg-path`). Never reads capture commands from project manifests."
  ([]
   (load-user-capture-config (shell-proc/user-config-path)))
  ([cfg-path]
   (if-let [cfg (shell-proc/load-user-config cfg-path)]
     (let [cap (:capture cfg)
           raw-cmds (merge (when (map? (:capture_commands cfg)) (:capture_commands cfg))
                           (when (map? (:capture_cmds cfg)) (:capture_cmds cfg))
                           (when (map? (:commands cap)) (:commands cap))
                           (when (map? (:cmds cap)) (:cmds cap))
                           (when (map? (:plugins cap)) (:plugins cap)))
           global-env (vec (keep #(when (and (string? %) (not (string/blank? %))) %)
                                 (or (:env_allowlist cap) (:env-allowlist cap) [])))]
       {:commands (normalize-commands-map raw-cmds)
        :env-allowlist global-env})
     {:commands {}
      :env-allowlist []})))

(defn resolve-capture-command
  "Resolves the allowlisted capture plugin `{:argv :env-allowlist}` for
  `provider-id` strictly from explicit `:capture-cmds` (CLI/Nix wrapper) or
  user-owned config (`:user-config-path` / `$XDG_CONFIG_HOME/citena/config.yaml`)."
  [provider-id opts]
  (let [user-cfg (if (contains? opts :user-capture-config)
                   (:user-capture-config opts)
                   (if-let [ucfg-path (:user-config-path opts)]
                     (load-user-capture-config ucfg-path)
                     (load-user-capture-config)))
        explicit-cmds (normalize-commands-map (:capture-cmds opts))
        merged-cmds (merge (:commands user-cfg) explicit-cmds)
        chosen (or (get merged-cmds provider-id)
                   (get merged-cmds "*"))]
    (if (nil? chosen)
      (result/err :capture/no-plugin
                  (str "No allowlisted capture plugin configured for provider " (pr-str provider-id)
                       "; configure via --capture-cmd or $XDG_CONFIG_HOME/citena/config.yaml")
                  [:capture :provider])
      (result/map-ok
       (validate-argv (:argv chosen))
       (fn [valid-argv]
         {:argv valid-argv
          :env-allowlist (vec (distinct (concat shell-proc/default-env-allowlist
                                                (:env-allowlist user-cfg)
                                                (:env-allowlist chosen)
                                                (:env-allowlist opts))))})))))

(defn- decode-wire-response
  [^String stdout-text]
  (let [parsed (try
                 (result/ok (json/parse-string stdout-text))
                 (catch Exception ex
                   (result/err :capture/invalid-json
                               (str "Capture plugin stdout is not valid JSON: " (.getMessage ex))
                               [:capture :stdout])))]
    (result/bind
     parsed
     (fn [raw]
       (if-not (map? raw)
         (result/err :capture/invalid-response
                     "Capture plugin response must be a JSON object"
                     [:capture :response])
         (let [decoded (m/decode wire-response-schema raw wire-key-transformer)]
           (if-let [explanation (m/explain wire-response-schema decoded)]
             (let [msgs (mapv :message (:errors (me/with-error-messages explanation)))]
               (result/err :capture/invalid-response
                           (str "Capture plugin response failed wire schema validation: "
                                (string/join "; " msgs))
                           [:capture :response]))
             (result/ok decoded))))))))

(defn- decode-payload-bytes
  [wire max-file-bytes]
  (let [raw-res
        (if (contains? wire :payload_utf8)
          (result/ok (.getBytes ^String (:payload_utf8 wire) StandardCharsets/UTF_8))
          (try
            (result/ok (.decode (Base64/getDecoder) ^String (:payload_base64 wire)))
            (catch IllegalArgumentException ex
              (result/err :capture/invalid-response
                          (str "Invalid payload_base64 in capture response: " (.getMessage ex))
                          [:capture :response :payload_base64]))))]
    (result/bind
     raw-res
     (fn [^bytes bs]
       (if (> (long (alength bs)) (long max-file-bytes))
         (result/err :capture/payload-too-large
                     (str "Captured payload size (" (alength bs)
                          " bytes) exceeds limits.max_file_bytes (" max-file-bytes ")")
                     [:capture :payload])
         (result/ok bs))))))

(defn invoke-capture-plugin
  "Invokes `argv` strictly via `clojure.java.process/start` with scrubbed
  environment, canonical JSON stdin payload, timeout, bounded stdout drain, and
  full process-tree teardown on timeout or overflow."
  ([argv request-payload]
   (invoke-capture-plugin argv request-payload {}))
  ([argv request-payload {:keys [timeout-seconds timeout-ms max-stdout-bytes env-allowlist env-map]
                          :or {env-allowlist shell-proc/default-env-allowlist}}]
   (let [cap-cfg (defaults/section :capture)
         eff-timeout-ms (long (or timeout-ms
                                  (* 1000 (long (or timeout-seconds
                                                    (:timeout_seconds cap-cfg)
                                                    60)))))
         eff-max-stdout (long (or max-stdout-bytes
                                  (:max_stdout_bytes cap-cfg)
                                  (:max_file_bytes (defaults/section :limits))
                                  16777216))
         scrubbed-env (shell-proc/scrub-env env-allowlist env-map)]
     (result/bind
      (validate-argv argv)
      (fn [cmd-vec]
        (let [^String payload-json (hash/canonical-json request-payload)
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
                  (result/err :capture/timeout
                              (str "Capture plugin exceeded timeout (" eff-timeout-ms " ms)")))
                (let [stdout-res (deref stdout-f 2000 ::drain-timeout)
                      stderr-res (deref stderr-f 2000 {:bytes (byte-array 0) :exceeded? false})]
                  (future-cancel stdin-f)
                  (vreset! finished-ok? true)
                  (cond
                    (or @stdout-exceeded
                        (and (map? stdout-res) (:exceeded? stdout-res)))
                    (result/err :capture/stdout-limit-exceeded
                                (str "Capture plugin stdout exceeded max_stdout_bytes (" eff-max-stdout ")"))

                    (= ::drain-timeout stdout-res)
                    (do
                      (shell-proc/destroy-and-cancel! proc [stdin-f stdout-f stderr-f])
                      (result/err :capture/timeout
                                  "Capture plugin stdout did not close before drain timeout"))

                    (:io-error? stdout-res)
                    (result/err :capture/io-error
                                "Failed reading capture plugin stdout stream")

                    (not (zero? exit-code))
                    (let [err-text (string/trim (String. ^bytes (:bytes stderr-res) StandardCharsets/UTF_8))]
                      (result/err :capture/command-failed
                                  (str "Capture plugin exited with code " exit-code
                                       (when (seq err-text) (str ": " err-text)))))

                    :else
                    (result/bind
                     (utf8/decode-strict (:bytes stdout-res)
                                         {:error-code :capture/invalid-utf8
                                          :error-prefix "Capture plugin stdout is not valid UTF-8"})
                     decode-wire-response)))))
            (catch IOException ex
              (result/err :capture/command-failed
                          (str "Failed to start capture plugin command: " (.getMessage ex))))
            (finally
              (when-not @finished-ok?
                (shell-proc/destroy-and-cancel! @proc-ref @futures-ref))))))))))

(defn- resolve-effective-stores
  [cfg witness opts]
  (let [user-stores (if (contains? opts :user-stores)
                      (:user-stores opts)
                      (:stores (if-let [ucfg-path (:user-config-path opts)]
                                 (shell-proc/load-user-config ucfg-path)
                                 (shell-proc/load-user-config))))]
    (defaults/merge-layered-stores
     {:cli-stores (:cli-stores opts)
      :user-stores user-stores
      :project-stores (or (:project-stores opts) (:stores cfg))
      :witness witness})))

(defn- resolve-fetch-cache-path
  [opts]
  (let [cache-opt (:fetch-cache-path opts)]
    (when-not (false? cache-opt)
      (if (string? cache-opt)
        cache-opt
        (shell-proc/user-cache-path)))))

(defn- read-cached-validators
  [cache-key witness providers-map opts]
  (when (and (some? cache-key)
             (not (string/blank? (str cache-key)))
             (provider/conditional-http? witness providers-map))
    (when-let [cache-path (resolve-fetch-cache-path opts)]
      (let [res (shell-proc/read-fetch-cache cache-path)]
        (when (result/ok? res)
          (let [entry (get-in res [:value :entries (str cache-key)])]
            (medley/assoc-some {}
                               :etag (:etag entry)
                               :last_modified (:last_modified entry))))))))

(defn- maybe-record-fetch-cache!
  [cache-key wire witness providers-map opts]
  (let [etag (:etag wire)
        last-mod (:last_modified wire)]
    (when (and (or (some? etag) (some? last-mod))
               (provider/conditional-http? witness providers-map))
      (when-let [cache-path (resolve-fetch-cache-path opts)]
        (shell-proc/update-fetch-cache-entry!
         cache-path
         cache-key
         (medley/assoc-some {}
                            :etag etag
                            :last_modified last-mod
                            :fetched_at (:fetched-at opts)))))))

(defn- build-and-validate-source-entry
  [wire matched norm-rel snapshot-sha256 providers-map]
  (let [raw-witness (:witness wire)
        kw-witness (update-keys raw-witness #(if (string? %) (keyword %) %))
        provider-id (or (:provider kw-witness) (:provider matched))
        descriptor (get providers-map provider-id)
        pres-url (or (:presentation_url wire)
                     (:presentation_url kw-witness)
                     (:presentation_url matched)
                     (provider/render-presentation-url kw-witness descriptor))
        enriched-witness
        (cond-> (medley/assoc-some kw-witness
                                   :provider provider-id
                                   :presentation_url pres-url)
          (and (some? (:attestation wire))
               (nil? (:attestation kw-witness)))
          (assoc :attestation (:attestation wire)))
        raw-entry {:path norm-rel
                   :witness enriched-witness
                   :snapshot {:path norm-rel
                              :sha256 snapshot-sha256
                              :mode :verbatim}}
        decoded (schema/decode :citena/SourceEntry raw-entry)]
    (result/map-error-path (schema/validate :citena/SourceEntry decoded) [:source_entry])))

(defn- default-source-id
  [matched norm-rel]
  (let [base (str (:provider matched) "-" norm-rel)]
    (-> base
        string/lower-case
        (string/replace #"[^a-z0-9_-]+" "-")
        (string/replace #"^-+|-+$" ""))))

(defn capture-url!
  "Explicit out-of-band capture pipeline:
  1. Validates `:project-defaults` (if any), failing closed with
     `:capture/untrusted-command` if project manifests declare capture commands.
  2. Routes `url` via `citena.routes` across shipped/user/project layers.
  3. Resolves the allowlisted capture plugin `argv` strictly from trusted
     CLI/Nix/user config.
  4. Invokes the plugin via `ProcessBuilder` `argv` with scrubbed env, timeout,
     and stdout byte caps.
  5. Validates the wire JSON response, enforces payload size and path
     containment, constructs and validates `:citena/SourceEntry`, and computes
     exact `snapshot_sha256` BEFORE writing any bytes.
  6. Atomically writes the vendored canonical snapshot strictly inside
     `out-dir` via `citena.shell.fs/write-bytes-atomically!`."
  [url out-dir opts]
  (if (or (nil? out-dir) (string/blank? (str out-dir)))
    (result/err :capture/missing-out "Capture requires --out <dir>" [:out])
    (result/let-ok [cfg (if (some? (:project-defaults opts))
                          (defaults/resolve-config (:project-defaults opts))
                          (defaults/shipped-defaults))
                    route-table (routes/resolve-route-table
                                 (medley/assoc-some {}
                                                    :routes (:routes opts)
                                                    :user-routes (:user-routes opts)
                                                    :project-routes (or (:project-routes opts)
                                                                        (get-in cfg [:routes]))))
                    ;; Use unredacted route match internally to pass real target to plugin.
                    matched (routes/match-url route-table url {:show-private true})
                    providers-map (provider/resolve-providers
                                   (medley/assoc-some {}
                                                      :user-providers (:user-providers opts)
                                                      :project-providers (:providers cfg)))
                    {:keys [argv env-allowlist]} (resolve-capture-command (:provider matched) opts)
                    :let [route-witness (medley/assoc-some {:provider (:provider matched)}
                                                           :kind (:witness_kind matched))
                          effective-stores (resolve-effective-stores cfg route-witness opts)
                          cached-validators (read-cached-validators
                                             (or url (:source-id opts))
                                             route-witness
                                             providers-map
                                             opts)
                          request-payload (cond-> (medley/assoc-some
                                                   {:protocol_version protocol-version
                                                    :provider (:provider matched)
                                                    :route_id (:route_id matched)
                                                    :url url
                                                    :presentation_url (:presentation_url matched)
                                                    :params (:params matched)
                                                    :target (:target matched)}
                                                   :etag (:etag cached-validators)
                                                   :last_modified (:last_modified cached-validators))
                                            (seq effective-stores) (assoc :stores effective-stores))
                          cap-cfg (:capture cfg)
                          max-file-bytes (or (:max-file-bytes opts)
                                             (get-in cfg [:limits :max_file_bytes])
                                             16777216)]
                    wire (invoke-capture-plugin
                          argv
                          request-payload
                          (medley/assoc-some {:env-allowlist env-allowlist}
                                             :env-map (:env-map opts)
                                             :timeout-seconds (or (:timeout-seconds opts)
                                                                  (:timeout_seconds cap-cfg))
                                             :timeout-ms (:timeout-ms opts)
                                             :max-stdout-bytes (or (:max-stdout-bytes opts)
                                                                   (:max_stdout_bytes cap-cfg))))]
      (if (true? (:not_modified wire))
        (let [display-route (routes/redact-route-match matched (select-keys opts [:show-private]))
              sid (or (when-not (string/blank? (:source-id opts)) (:source-id opts))
                      (default-source-id matched "not-modified"))]
          (maybe-record-fetch-cache! (or url sid) wire route-witness providers-map opts)
          (result/ok (medley/assoc-some {:source_id sid
                                         :not_modified true
                                         :out_dir out-dir
                                         :route display-route}
                                        :etag (:etag wire)
                                        :last_modified (:last_modified wire))))
        (result/let-ok [payload-bytes (decode-payload-bytes wire max-file-bytes)
                        norm-rel (emit/normalize-relative-path (:suggested_rel_path wire))
                        :let [snapshot-sha256 (hash/sha256-bytes payload-bytes)]
                        source-entry (build-and-validate-source-entry
                                      wire matched norm-rel snapshot-sha256 providers-map)
                        write-res (fs/write-bytes-atomically! out-dir {norm-rel payload-bytes})]
          (let [display-route (routes/redact-route-match matched (select-keys opts [:show-private]))
                sid (or (when-not (string/blank? (:source-id opts)) (:source-id opts))
                        (default-source-id matched norm-rel))]
            (maybe-record-fetch-cache! (or url sid) wire (:witness source-entry) providers-map opts)
            (result/ok {:source_id sid
                        :path norm-rel
                        :out_dir (:out-dir write-res)
                        :format (keyword (:format wire))
                        :snapshot_sha256 snapshot-sha256
                        :route display-route
                        :source_entry source-entry
                        :bytes payload-bytes})))))))

(defn- resolve-source-target-rel
  [source-id source-entry wire]
  (let [raw-rel (or (get-in source-entry [:snapshot :path])
                    (sources/snapshot-rel-path source-id (:path source-entry) source-entry {source-id source-entry})
                    (when-let [rp (or (:path source-entry)
                                      (get-in source-entry [:witness :path])
                                      (:suggested_rel_path wire))]
                      (str source-id "/" rp)))]
    (if (string/blank? raw-rel)
      (result/err :capture/missing-path
                  (str "Cannot determine snapshot path for source " source-id)
                  [:snapshot :path])
      (emit/normalize-relative-path raw-rel))))

(defn acquire-source-bytes
  "Acquires upstream bytes for a declared `SourceEntry` strictly through an
  allowlisted capture plugin, slicing any declared `snapshot.excerpt` spec
  deterministically without writing to disk."
  [source-id source-entry opts]
  (result/let-ok [cfg (if (some? (:project-defaults opts))
                        (defaults/resolve-config (:project-defaults opts))
                        (defaults/shipped-defaults))
                  providers-map (provider/resolve-providers
                                 (medley/assoc-some {}
                                                    :user-providers (:user-providers opts)
                                                    :project-providers (or (:project-providers opts)
                                                                           (:providers opts)
                                                                           (:providers cfg))))
                  :let [witness (:witness source-entry)
                        descriptor (provider/resolve-witness-descriptor witness providers-map)
                        url (provider/render-fetch-url witness descriptor)
                        effective-stores (resolve-effective-stores cfg witness opts)
                        cached-validators (read-cached-validators
                                           (or url source-id)
                                           witness
                                           providers-map
                                           opts)
                        witness-previous-rev (or (:rev witness) (:head_rev witness))]
                  {:keys [provider-id request-payload]}
                  (if (some? url)
                    (result/let-ok [route-table (routes/resolve-route-table
                                                 (medley/assoc-some {}
                                                                    :routes (:routes opts)
                                                                    :user-routes (:user-routes opts)
                                                                    :project-routes (or (:project-routes opts)
                                                                                        (get-in cfg [:routes]))))
                                    matched (routes/match-url route-table url {:show-private true})]
                      (let [eff-provider (or (:provider witness) (:provider matched))]
                        (result/ok {:provider-id eff-provider
                                    :request-payload (cond-> (medley/assoc-some
                                                              {:protocol_version protocol-version
                                                               :provider eff-provider
                                                               :route_id (:route_id matched)
                                                               :source_id source-id
                                                               :url url
                                                               :presentation_url (:presentation_url matched)
                                                               :params (:params matched)
                                                               :target (:target matched)}
                                                              :etag (:etag cached-validators)
                                                              :last_modified (:last_modified cached-validators)
                                                              :previous_rev witness-previous-rev)
                                                       (seq effective-stores) (assoc :stores effective-stores))})))
                    (let [eff-provider (provider/provider-id-for-witness witness)]
                      (if (string/blank? eff-provider)
                        (result/err :capture/missing-provider
                                    (str "Cannot determine capture provider for source " source-id)
                                    [:witness :provider])
                        (result/ok {:provider-id eff-provider
                                    :request-payload (cond-> (medley/assoc-some
                                                              {:protocol_version protocol-version
                                                               :provider eff-provider
                                                               :source_id source-id
                                                               :witness witness}
                                                              :etag (:etag cached-validators)
                                                              :last_modified (:last_modified cached-validators)
                                                              :previous_rev witness-previous-rev)
                                                       (seq effective-stores) (assoc :stores effective-stores))}))))
                  {:keys [argv env-allowlist]} (resolve-capture-command provider-id opts)
                  :let [cap-cfg (:capture cfg)
                        max-file-bytes (or (:max-file-bytes opts)
                                           (get-in cfg [:limits :max_file_bytes])
                                           16777216)
                        max-ast-nodes (or (:max-ast-nodes opts)
                                          (get-in cfg [:limits :max_ast_nodes]))]
                  wire (invoke-capture-plugin
                        argv
                        request-payload
                        (medley/assoc-some {:env-allowlist env-allowlist}
                                           :env-map (:env-map opts)
                                           :timeout-seconds (or (:timeout-seconds opts)
                                                                (:timeout_seconds cap-cfg))
                                           :timeout-ms (:timeout-ms opts)
                                           :max-stdout-bytes (or (:max-stdout-bytes opts)
                                                                 (:max_stdout_bytes cap-cfg))))]
    (if (true? (:not_modified wire))
      (do
        (maybe-record-fetch-cache! (or url source-id) wire witness providers-map opts)
        (result/ok (medley/assoc-some
                    {:source_id source-id
                     :provider provider-id
                     :not_modified true
                     :mode (or (get-in source-entry [:snapshot :mode]) :verbatim)}
                    :path (or (get-in source-entry [:snapshot :path])
                              (:path source-entry)
                              (:path witness))
                    :sha256 (get-in source-entry [:snapshot :sha256])
                    :previous_sha256 (get-in source-entry [:snapshot :sha256])
                    :upstream_sha256 (get-in source-entry [:snapshot :upstream_sha256]))))
      (result/let-ok [upstream-bytes (decode-payload-bytes wire max-file-bytes)
                      snap-rel (resolve-source-target-rel source-id source-entry wire)
                      extracted (snapshot/extract-excerpt
                                 upstream-bytes
                                 (or (:snapshot source-entry) {:mode :verbatim})
                                 (medley/assoc-some {:max-file-bytes max-file-bytes
                                                     :max-ast-nodes max-ast-nodes}
                                                    :parsers (:parsers opts)))]
        (maybe-record-fetch-cache! (or url source-id) wire witness providers-map opts)
        (let [ancestry-status (some-> (:ancestry_status wire) keyword)
              observed-rev (:observed_rev wire)
              previous-rev (or (:previous_rev wire)
                               (when (or (some? observed-rev) (some? ancestry-status))
                                 witness-previous-rev))]
          (result/ok (medley/assoc-some
                      {:source_id source-id
                       :provider provider-id
                       :path snap-rel
                       :mode (:mode extracted)
                       :sha256 (:sha256 extracted)
                       :upstream_sha256 (:upstream_sha256 extracted)
                       :bytes (:bytes extracted)
                       :upstream_bytes upstream-bytes
                       :previous_sha256 (get-in source-entry [:snapshot :sha256])
                       :format (keyword (:format wire))}
                      :ancestry_status ancestry-status
                      :previous_rev previous-rev
                      :observed_rev observed-rev)))))))

(defn fetch-source!
  "Acquires a remote artifact for declared `source-id` via an allowlisted
  capture plugin, applies any declared `snapshot.excerpt` spec, and writes the
  resulting bytes atomically into `snapshots-root-dir`."
  [source-id source-entry snapshots-root-dir opts]
  (result/let-ok [acq (acquire-source-bytes source-id source-entry opts)]
    (if (true? (:not_modified acq))
      (result/ok (medley/assoc-some
                  {:source_id source-id
                   :provider (:provider acq)
                   :snapshots_dir snapshots-root-dir
                   :mode (:mode acq)
                   :action :not_modified
                   :not_modified true
                   :changed false}
                  :path (:path acq)
                  :sha256 (:sha256 acq)
                  :previous_sha256 (:previous_sha256 acq)))
      (result/let-ok [write-res (fs/write-bytes-atomically! snapshots-root-dir {(:path acq) (:bytes acq)})]
        (let [action (if (seq (:written write-res)) :written :unchanged)]
          (result/ok (medley/assoc-some
                      {:source_id source-id
                       :provider (:provider acq)
                       :path (:path acq)
                       :snapshots_dir (:out-dir write-res)
                       :mode (:mode acq)
                       :action action
                       :sha256 (:sha256 acq)
                       :changed (not= (:sha256 acq) (:previous_sha256 acq))}
                      :previous_sha256 (:previous_sha256 acq)
                      :upstream_sha256 (when (= :excerpt (:mode acq))
                                         (:upstream_sha256 acq)))))))))
