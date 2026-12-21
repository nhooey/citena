(ns citena.shell.parser-worker
  "Persistent stdio NDJSON external parser worker implementing
  `citena.parser/ContentParser` and `java.io.Closeable`.

  Starts one long-lived child process per configured parser format for the
  lifetime of a `citena` run (zero per-citation fork overhead), launches
  strictly via `clojure.java.process/start` argv vectors with scrubbed
  environments (`citena.shell.proc`), enforces per-request timeouts and bounded
  NDJSON frame byte caps (never unbounded `readLine`), and tears down the full
  process tree on close, crash, timeout, or frame overflow.

  Worker commands are resolved strictly from CLI `--parser-worker`, Nix
  wrappers, or user-owned `$XDG_CONFIG_HOME/citena/config.yaml` — never from
  untrusted project manifests."
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.markdown :as markdown]
   [citena.parser :as parser]
   [citena.result :as result]
   [citena.shell.proc :as shell-proc]
   [citena.utf8 :as utf8]
   [clojure.java.process :as proc]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.io BufferedInputStream Closeable IOException OutputStream)
   (java.nio.charset StandardCharsets)
   (java.util Base64)))

(def protocol-version
  "NDJSON external parser worker wire protocol version."
  1)

(defn validate-argv
  "Validates that `argv` is a non-empty vector of strings without NUL bytes."
  [argv]
  (shell-proc/validate-argv argv {:error-code :parser/invalid-command
                                  :label "Parser worker command"}))

(defn load-user-parser-workers
  "Reads an optional user-level `:parser_workers` map `{format-kw argv-vec}`
  from `$XDG_CONFIG_HOME/citena/config.yaml` (or `~/.config/citena/config.yaml`).
  Never reads worker commands from project manifests."
  ([]
   (load-user-parser-workers (shell-proc/user-config-path)))
  ([cfg-path]
   (when-let [cfg (shell-proc/load-user-config cfg-path)]
     (let [workers (:parser_workers cfg)]
       (when (map? workers)
         (into {}
               (keep (fn [[k v]]
                       (let [fmt (if (keyword? k) k (keyword (str k)))]
                         (when (sequential? v)
                           [fmt (vec v)]))))
               workers))))))

(defn parse-cli-worker-spec
  "Parses a CLI `--parser-worker <format>=<argv>` string into `[format-kw argv-vec]`
  wrapped in a `citena.result` envelope."
  [spec]
  (if-not (and (string? spec) (not (string/blank? spec)))
    (result/err :parser/invalid-command
                "Parser worker flag must have the form <format>=<command ...>")
    (let [eq-idx (.indexOf ^String spec (int \=))]
      (if (or (neg? eq-idx) (zero? eq-idx) (>= (inc eq-idx) (.length ^String spec)))
        (result/err :parser/invalid-command
                    (str "Parser worker flag must have the form <format>=<command ...>, got: " (pr-str spec)))
        (let [fmt-str (string/trim (subs spec 0 eq-idx))
              cmd-str (string/trim (subs spec (inc eq-idx)))
              argv (into [] (remove string/blank?) (string/split cmd-str #"\s+"))]
          (if (string/blank? fmt-str)
            (result/err :parser/invalid-command "Parser worker format must not be blank")
            (result/map-ok
             (validate-argv argv)
             (fn [valid-argv]
               [(keyword fmt-str) valid-argv]))))))))

(defn- encode-base64
  ^String [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))

(defn- decode-base64
  ^bytes [^String s]
  (.decode (Base64/getDecoder) s))

(defn- decode-error-code
  [code-str]
  (if (and (string? code-str) (pos? (count code-str)))
    (let [slash (.indexOf ^String code-str (int \/))]
      (if (pos? slash)
        (keyword (subs code-str 0 slash) (subs code-str (inc slash)))
        (keyword "parser" code-str)))
    :parser/worker-failed))

(defn- decode-error-path
  [raw-path]
  (if (sequential? raw-path)
    (mapv #(if (string? %) (keyword %) %) raw-path)
    []))

(defn- decode-address
  [raw-addr]
  (when (map? raw-addr)
    (let [kw-map (update-keys raw-addr #(if (string? %) (keyword %) %))]
      (cond-> kw-map
        (string? (:kind kw-map)) (update :kind keyword)
        (sequential? (:heading_path kw-map)) (update :heading_path vec)
        (sequential? (:exclude kw-map)) (update :exclude vec)))))

(defn- decode-container-record
  [raw]
  (let [kind (some-> (get raw "kind") keyword)
        raw-bytes (if-let [b64 (get raw "raw_bytes_base64")]
                    (decode-base64 b64)
                    (if-let [t (get raw "text")]
                      (.getBytes ^String t StandardCharsets/UTF_8)
                      (byte-array 0)))
        text (or (get raw "text")
                 (String. ^bytes raw-bytes StandardCharsets/UTF_8))
        rendered (or (get raw "rendered_text") text)
        norm-mode (if-let [nm (get raw "normalization_mode")]
                    (keyword nm)
                    (parser/normalization-mode-for kind))
        addr (decode-address (get raw "address"))
        hp (when (sequential? (get raw "heading_path")) (vec (get raw "heading_path")))
        bsp (when (sequential? (get raw "base_slug_path")) (vec (get raw "base_slug_path")))]
    (medley/assoc-some {:kind kind
                        :address addr
                        :byte-start (long (or (get raw "byte_start") 0))
                        :byte-end (long (or (get raw "byte_end") (alength raw-bytes)))
                        :raw-bytes raw-bytes
                        :text text
                        :rendered-text rendered
                        :normalization-mode norm-mode}
                       :heading-path hp
                       :base-slug-path bsp
                       :slug (get raw "slug")
                       :base-slug (get raw "base_slug")
                       :heading-level (get raw "heading_level")
                       :heading-style (some-> (get raw "heading_style") keyword)
                       :heading-text (get raw "heading_text")
                       :index (get raw "index")
                       :lang (get raw "lang")
                       :nested? (when (contains? raw "nested") (boolean (get raw "nested")))
                       :pointer (get raw "pointer"))))

(defn- encode-selector
  [selector]
  (when (map? selector)
    (into {}
          (map (fn [[k v]]
                 [(name k) (if (keyword? v) (name v) v)]))
          selector)))

(defn- kill-worker-state!
  [state-atom]
  (let [{:keys [process stderr-future]} @state-atom]
    (swap! state-atom assoc
           :process nil
           :stdin nil
           :stdout nil
           :stderr-future nil
           :dead? true)
    (shell-proc/destroy-and-cancel! process (when stderr-future [stderr-future]))))

(defn- send-and-read-frame!
  [state-atom {:keys [timeout-ms max-frame-bytes]} req-map]
  (let [{:keys [^Process process ^OutputStream stdin ^BufferedInputStream stdout]} @state-atom]
    (if (or (nil? process) (not (.isAlive process)))
      (do
        (kill-worker-state! state-atom)
        (result/err :parser/worker-failed "External parser worker process is not running"))
      (let [req-line (str (json/generate-string req-map) "\n")
            req-bytes (.getBytes req-line StandardCharsets/UTF_8)]
        (try
          (.write stdin req-bytes)
          (.flush stdin)
          (let [read-f (future
                         (try
                           (shell-proc/read-bounded-line stdout max-frame-bytes)
                           (catch IOException ex
                             {:status :io-error :message (.getMessage ex)})))
                res (deref read-f timeout-ms ::timeout)]
            (cond
              (= ::timeout res)
              (do
                (future-cancel read-f)
                (kill-worker-state! state-atom)
                (result/err :parser/worker-timeout
                            (str "External parser worker exceeded request timeout (" timeout-ms " ms)")))

              (= :exceeded (:status res))
              (do
                (kill-worker-state! state-atom)
                (result/err :parser/frame-too-large
                            (str "External parser worker response exceeded max_frame_bytes (" max-frame-bytes ")")))

              (= :eof (:status res))
              (do
                (kill-worker-state! state-atom)
                (result/err :parser/worker-failed
                            "External parser worker closed stdout unexpectedly (EOF)"))

              (= :io-error (:status res))
              (do
                (kill-worker-state! state-atom)
                (result/err :parser/worker-failed
                            (str "I/O error reading external parser worker stdout: " (:message res))))

              :else
              (result/bind
               (utf8/decode-strict (:bytes res)
                                   {:error-code :parser/worker-failed
                                    :error-prefix "External parser worker returned invalid UTF-8"})
               (fn [line-str]
                 (try
                   (let [parsed (json/parse-string line-str)]
                     (cond
                       (not (map? parsed))
                       (do
                         (kill-worker-state! state-atom)
                         (result/err :parser/worker-failed "External parser worker response must be a JSON object"))

                       (not= (get req-map "id") (get parsed "id"))
                       (do
                         (kill-worker-state! state-atom)
                         (result/err :parser/worker-failed
                                     (str "External parser worker response id mismatch: expected "
                                          (get req-map "id") ", got " (get parsed "id"))))

                       (true? (get parsed "ok"))
                       (result/ok parsed)

                       :else
                       (let [err-obj (get parsed "error")
                             code (decode-error-code (get err-obj "code"))
                             msg (or (get err-obj "message") "External parser worker returned an error")
                             path (decode-error-path (get err-obj "path"))]
                         (result/err code msg path))))
                   (catch Exception ex
                     (kill-worker-state! state-atom)
                     (result/err :parser/worker-failed
                                 (str "External parser worker returned malformed JSON: " (.getMessage ex)))))))))
          (catch IOException ex
            (kill-worker-state! state-atom)
            (result/err :parser/worker-failed
                        (str "Failed writing to external parser worker stdin: " (.getMessage ex)))))))))

(defn- ensure-started!
  [state-atom {:keys [argv format scrubbed-env] :as cfg}]
  (let [{:keys [closed? dead? process]} @state-atom]
    (cond
      closed?
      (result/err :parser/worker-closed "External parser worker has already been closed")

      (and (some? process) (.isAlive ^Process process))
      (result/ok @state-atom)

      dead?
      (result/err :parser/worker-failed "External parser worker terminated after a previous failure")

      :else
      (result/bind
       (validate-argv argv)
       (fn [cmd-vec]
         (try
           (let [^Process p (apply proc/start {:clear-env true :env scrubbed-env} cmd-vec)
                 stdin (proc/stdin p)
                 stdout (BufferedInputStream. (proc/stdout p) 16384)
                 stderr-f (future
                            (try
                              (shell-proc/read-bounded-drain (proc/stderr p) 65536 nil)
                              (catch IOException _ {:bytes (byte-array 0) :exceeded? false})))
                 req-id (:next-id (swap! state-atom
                                         (fn [s]
                                           (-> s
                                               (assoc :process p
                                                      :stdin stdin
                                                      :stdout stdout
                                                      :stderr-future stderr-f)
                                               (update :spawns inc)
                                               (update :next-id inc)))))
                 hello-res (send-and-read-frame!
                            state-atom cfg
                            {"protocol_version" protocol-version
                             "id" req-id
                             "op" "hello"})]
             (if (result/err? hello-res)
               hello-res
               (let [resp (:value hello-res)
                     formats (set (map keyword (get resp "formats")))]
                 (if (and (some? format) (seq formats) (not (contains? formats format)))
                   (do
                     (kill-worker-state! state-atom)
                     (result/err :parser/unsupported-format
                                 (str "External parser worker does not support format " (name format)
                                      " (advertised: " (pr-str formats) ")")))
                   (do
                     (swap! state-atom assoc :hello resp)
                     (result/ok @state-atom))))))
           (catch IOException ex
             (kill-worker-state! state-atom)
             (result/err :parser/worker-failed
                         (str "Failed to start external parser worker: " (.getMessage ex))))))))))

(defn- invoke-op!
  [lock state-atom {:keys [format] :as cfg} op raw-bytes selector opts]
  (locking lock
    (result/let-ok [_ (ensure-started! state-atom cfg)
                    ^bytes bs (markdown/->utf8-bytes raw-bytes)
                    :let [lims (defaults/section :limits)
                          max-bytes (if (contains? opts :max-file-bytes)
                                      (:max-file-bytes opts)
                                      (:max_file_bytes lims))
                          max-nodes (if (contains? opts :max-ast-nodes)
                                      (:max-ast-nodes opts)
                                      (:max_ast_nodes lims))
                          req-id (:next-id (swap! state-atom update :next-id inc))
                          req (cond-> {"protocol_version" protocol-version
                                       "id" req-id
                                       "op" op
                                       "format" (name format)
                                       "payload_base64" (encode-base64 bs)
                                       "limits" (medley/assoc-some {}
                                                                   "max_file_bytes" max-bytes
                                                                   "max_ast_nodes" max-nodes)}
                                (some? selector)
                                (assoc "selector" (encode-selector selector)))]]
      (send-and-read-frame! state-atom cfg req))))

(defrecord ParserWorker [lock state-atom cfg]
  parser/ContentParser
  (list-containers [_ raw-bytes opts]
    (result/map-ok
     (invoke-op! lock state-atom cfg "list_containers" raw-bytes nil opts)
     (fn [resp]
       (mapv decode-container-record (get resp "containers")))))

  (extract-container [_ raw-bytes selector opts]
    (result/map-ok
     (invoke-op! lock state-atom cfg "extract_container" raw-bytes selector opts)
     (fn [resp]
       (decode-container-record (get resp "container")))))

  (render-plain-text [_ raw-bytes selector opts]
    (result/map-ok
     (invoke-op! lock state-atom cfg "render_plain_text" raw-bytes selector opts)
     (fn [resp]
       (get resp "rendered_text"))))

  Closeable
  (close [_]
    (locking lock
      (let [{:keys [^Process process ^OutputStream stdin stderr-future]} @state-atom]
        (swap! state-atom assoc :closed? true)
        (when (and (some? process) (.isAlive process))
          (try
            (let [req-id (:next-id (swap! state-atom update :next-id inc))
                  shutdown-cfg (assoc cfg :timeout-ms (min 1000 (:timeout-ms cfg)))]
              (send-and-read-frame! state-atom shutdown-cfg
                                    {"protocol_version" protocol-version
                                     "id" req-id
                                     "op" "shutdown"}))
            (catch Exception _ nil))
          (try
            (when stdin (.close stdin))
            (catch Exception _ nil))
          (deref (proc/exit-ref process) 500 nil))
        (swap! state-atom assoc :process nil :stdin nil :stdout nil :stderr-future nil)
        (shell-proc/destroy-and-cancel! process (when stderr-future [stderr-future]))))))

(defn worker-stats
  "Returns diagnostic lifecycle counters `{:spawns :requests :alive? :closed? :hello}`
  for a `ParserWorker` instance."
  [^ParserWorker worker]
  (let [{:keys [spawns next-id ^Process process closed? hello]} @(:state-atom worker)]
    {:spawns spawns
     :requests next-id
     :alive? (boolean (and (some? process) (.isAlive process)))
     :closed? (boolean closed?)
     :hello hello}))

(defn start-worker
  "Creates a persistent stdio NDJSON `ParserWorker` implementing
  `citena.parser/ContentParser` and `java.io.Closeable` for `format` (`:markdown`,
  `:html`, etc.) backed by `argv`.

  By default starts lazily on first request; pass `:eager? true` to spawn and
  perform the `hello` handshake immediately."
  ([format argv]
   (start-worker format argv {}))
  ([format argv {:keys [timeout-seconds timeout-ms max-frame-bytes env-allowlist env-map eager?]
                 :or {env-allowlist shell-proc/default-env-allowlist
                      eager? false}}]
   (result/bind
    (validate-argv argv)
    (fn [valid-argv]
      (let [pw-cfg (defaults/section :parser_worker)
            eff-timeout-ms (long (or timeout-ms
                                     (* 1000 (long (or timeout-seconds
                                                       (:timeout_seconds pw-cfg)
                                                       30)))))
            eff-max-frame (long (or max-frame-bytes
                                    (:max_frame_bytes pw-cfg)
                                    33554432))
            scrubbed-env (shell-proc/scrub-env env-allowlist env-map)
            cfg {:format (keyword format)
                 :argv valid-argv
                 :timeout-ms eff-timeout-ms
                 :max-frame-bytes eff-max-frame
                 :scrubbed-env scrubbed-env}
            state-atom (atom {:process nil
                              :stdin nil
                              :stdout nil
                              :stderr-future nil
                              :next-id 0
                              :spawns 0
                              :dead? false
                              :closed? false
                              :hello nil})
            worker (->ParserWorker (Object.) state-atom cfg)]
        (if eager?
          (let [res (ensure-started! state-atom cfg)]
            (if (result/ok? res)
              (result/ok worker)
              (do
                (.close worker)
                res)))
          (result/ok worker)))))))

(defn open-workers
  "Starts persistent `ParserWorker` instances for a map `{format-kw argv-vec}`
  (e.g., merged from user XDG config and CLI `--parser-worker`), returning
  `{:ok true :value {format-kw ParserWorker}}` or closing any already-started
  workers on error."
  ([worker-specs]
   (open-workers worker-specs {}))
  ([worker-specs opts]
   (if (empty? worker-specs)
     (result/ok {})
     (loop [remaining (seq worker-specs)
            started {}]
       (if-let [[fmt argv] (first remaining)]
         (let [res (start-worker fmt argv opts)]
           (if (result/ok? res)
             (recur (rest remaining) (assoc started (keyword fmt) (:value res)))
             (do
               (doseq [^Closeable w (vals started)]
                 (try (.close w) (catch Exception _ nil)))
               res)))
         (result/ok started))))))

(defn close-workers!
  "Deterministically closes every `Closeable` worker in `workers-map`."
  [workers-map]
  (doseq [^Closeable w (vals workers-map)]
    (when (instance? Closeable w)
      (try
        (.close w)
        (catch Exception _ nil)))))
