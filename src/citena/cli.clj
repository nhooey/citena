(ns citena.cli
  "Static AOT-safe offline CLI shell for `citena` built on `babashka/cli`.

  Zero `requiring-resolve` calls are used so GraalVM `native-image` closed-world
  analysis stays intact.

  Exit-code contract `(outcome, --strict) -> exit-code`:
  - `0`: fresh, `ambient_update`, or non-strict `context_drift` / `:watch` gap / `inconclusive` ledger row.
  - `1`: `quote_drift`, stale/missing/corrupt `synth.lock.json`, broken graph/cycle, `changed` or expired observation ledger, or `--strict`-escalated `context_drift` / `:watch` gap / `inconclusive` ledger row.
  - `2`: CLI usage error, YAML/JSON schema validation failure, I/O error, or path/symlink containment violation."
  (:gen-class)
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as bfs]
   [citena.api :as api]
   [citena.cli.format :as cli-fmt]
   [citena.defaults :as defaults]
   [citena.frontend :as frontend]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.capture-cmd :as capture-cmd]
   [citena.shell.fs :as fs]
   [citena.shell.parser-worker :as parser-worker]
   [citena.shell.proc :as proc]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private version-resource "citena/VERSION")

(def ^:private cached-version
  (delay
    (if-let [url (io/resource version-resource)]
      (string/trim (slurp url :encoding "UTF-8"))
      "unknown")))

(defn citena-version
  "Returns the shipped `citena` version string from `resources/citena/VERSION`."
  []
  @cached-version)

(def ^:dynamic *working-dir*
  "Working directory used for default `./citena/` project discovery when
  `--project` is omitted."
  ".")

(def ^:private exit-ok 0)
(def ^:private exit-check-failed 1)
(def ^:private exit-usage-or-io 2)

(defn- corrupt-synth-lock-error?
  [err]
  (let [path (:path err)
        code (:code err)]
    (and (= :synth-lock (first path))
         (contains? #{:api/invalid-json :schema/invalid :fs/json-parse-error} code))))

(defn exit-code-for-error
  "Maps a structured `citena.result` error map to CLI exit code `1` (graph,
  policy gate, or corrupt `synth.lock.json`) or `2` (usage, schema, I/O, or
  containment)."
  [err]
  (let [code (:code err)
        ns-part (when (keyword? code) (namespace code))]
    (cond
      (= "graph" ns-part) exit-check-failed
      (= "policy" ns-part) exit-check-failed
      (corrupt-synth-lock-error? err) exit-check-failed
      :else exit-usage-or-io)))

(defn exit-code-for-errors
  "Computes the CLI exit code for a non-empty vector of structured error maps."
  [errors]
  (if (and (seq errors) (every? #(= exit-check-failed (exit-code-for-error %)) errors))
    exit-check-failed
    exit-usage-or-io))

(defn- error-response
  [fmt errors]
  (merge {:exit (exit-code-for-errors errors)}
         (cli-fmt/format-error-output fmt errors)))

(defn- result->cli-response
  ([fmt res ok-fn]
   (result->cli-response fmt res ok-fn error-response))
  ([fmt res ok-fn err-resp-fn]
   (if (result/err? res)
     (err-resp-fn fmt (:errors res))
     (ok-fn (:value res)))))

(defn- read-yaml-or-json-file
  [path]
  (let [lower (string/lower-case path)]
    (if (or (string/ends-with? lower ".yaml")
            (string/ends-with? lower ".yml"))
      (fs/read-yaml-file path)
      (fs/read-json-file path))))

(defn- check-or-write-outputs
  [opts fmt out-dir files {:keys [check-ok check-fail write-human-fn]}]
  (if (:check opts)
    (result->cli-response
     fmt
     (fs/check-outputs out-dir files)
     (fn [chk]
       {:exit (if (:up-to-date? chk) exit-ok exit-check-failed)
        :out (if (= "json" fmt)
               (cli-fmt/format-json chk)
               (if (:up-to-date? chk) check-ok check-fail))
        :err ""}))
    (result->cli-response
     fmt
     (fs/write-outputs-atomically! out-dir files)
     (fn [wr]
       {:exit exit-ok
        :out (if (= "json" fmt)
               (cli-fmt/format-json wr)
               (write-human-fn wr))
        :err ""}))))

(defn- split-cmd-argv
  "Splits trailing `--cmd ARGV...` or `--cmd=PROG ARGV...` out of raw CLI args
  before `babashka.cli` option parsing so downstream flags are never swallowed
  by `citena synth`."
  [args]
  (let [v (vec args)
        idx (first (keep-indexed (fn [i a]
                                   (when (or (= "--cmd" a)
                                             (string/starts-with? (str a) "--cmd="))
                                     i))
                                 v))]
    (if (nil? idx)
      [v nil]
      (let [tok (nth v idx)
            before (subvec v 0 idx)
            after (subvec v (inc idx))
            trimmed-after (if (= "--" (first after))
                            (vec (rest after))
                            (vec after))]
        (if (= "--cmd" tok)
          [before trimmed-after]
          [before (into [(subs tok (count "--cmd="))] trimmed-after)])))))

(defn- format-expected-label
  [allowed-formats]
  (let [ordered (vec (sort allowed-formats))]
    (case (count ordered)
      1 (first ordered)
      2 (str (first ordered) " or " (second ordered))
      (str (string/join ", " (pop ordered)) ", or " (peek ordered)))))

(defn- format-option-spec
  [allowed-formats default-fmt ref]
  (let [expected (format-expected-label allowed-formats)]
    {:ref ref
     :coerce :string
     :default default-fmt
     :desc "Output format"
     :validate {:pred allowed-formats
                :ex-msg (fn [{:keys [value]}]
                          (str "Invalid --format value (expected " expected "): " value))}}))

(def ^:private default-format-opt
  (format-option-spec #{"human" "json"} "human" "<human|json>"))

(def ^:private yaml-format-opt
  (format-option-spec #{"human" "json" "yaml"} "yaml" "<yaml|json|human>"))

(def ^:private project-config-spec
  {:project {:ref "<dir>" :coerce :string :desc "Project directory (default ./citena/ or .)"}
   :config {:ref "<file>" :coerce :string :desc "Override citena.yaml configuration path"}})

(def ^:private user-config-spec
  {:user-config {:ref "<file>" :coerce :string :desc "Override user config.yaml path (default $XDG_CONFIG_HOME/citena/config.yaml)"}})

(def ^:private privacy-spec
  {:show-private {:coerce :boolean :desc "Disable private witness or route redaction"}})

(def ^:private source-mount-spec
  {:source {:ref "<ID=PATH>" :coerce [:string] :desc "Read-only source directory mapping (repeatable)"}
   :allow-store-root {:ref "<path>" :coerce [:string] :desc "Declared read-only /nix/store symlink root (repeatable)"}
   :parser-worker {:ref "<FMT=CMD>" :coerce [:string] :desc "External NDJSON parser worker command (repeatable)"}})

(def ^:private capture-plugin-spec
  {:capture-cmd {:ref "<PROV=CMD>" :coerce [:string] :desc "Allowlisted out-of-band capture plugin command (repeatable)"}
   :env-allow {:ref "<VAR>" :coerce [:string] :desc "Additional allowlisted env/secret variable name (repeatable)"}})

(def ^:private project-base-spec
  (merge project-config-spec
         source-mount-spec
         privacy-spec
         {:document {:ref "<file>" :desc "Override Hybrid B or IR document path"}
          :sources {:ref "<file>" :desc "Override sources.yaml path"}
          :citations {:ref "<file>" :desc "Override citations.yaml path"}
          :frontend {:ref "<id>" :coerce :string :desc "Authoring frontend ID (yaml-tree|manifests)"}
          :format default-format-opt}))

(def ^:private common-spec
  (merge project-base-spec
         {:ledger {:ref "<file>" :coerce [] :desc "Observation ledger path (repeatable)"}
          :lock {:ref "<file>" :desc "Override synth.lock.json path"}
          :watch {:ref "<file>" :desc "Override watch.yaml path"}}))

(def ^:private ledger-eval-spec
  {:as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger expiration checks"}
   :target-release {:ref "<ver>" :desc "Target release version for release_range checks"}})

(def ^:private drift-audit-spec
  {:strict {:coerce :boolean :desc "Escalate context_drift and watch gaps to exit 1"}
   :full-audit {:coerce :boolean :desc "Disable layered short-circuiting and recompute all Level 1-3 hashes"}
   :show-suppressed {:coerce :boolean :desc "Display suppressed outer-churn items in human output"}
   :no-suppress {:coerce :boolean :desc "Disable outer_churn: suppress globally and evaluate raw ambient_update"}})

(defn- non-blank-required-spec
  [ref desc missing-msg]
  {:ref ref
   :coerce :string
   :require true
   :desc desc
   :validate {:pred (complement string/blank?)
              :ex-msg (constantly missing-msg)}})

(def ^:private pin-spec
  (merge project-config-spec
         user-config-spec
         source-mount-spec
         capture-plugin-spec
         {:file {:ref "<path>" :coerce :string :desc "Direct offline UTF-8 source file path"}
          :url {:ref "<url>" :coerce :string :desc "Out-of-band URL to route and capture before offline pinning (requires --out)"}
          :out {:ref "<dir>" :coerce :string :desc "Target directory for vendored canonical snapshot (used with --url)"}
          :sources {:ref "<file>" :coerce :string :desc "Optional sources.yaml catalog for volatility profile and policy resolution"}
          :source-id {:ref "<ID>" :coerce :string :desc "Source ID for emitted citation (required with --source, --sources, and for pinning with --file)"}
          :path {:ref "<relpath>" :coerce :string :desc "Relative path inside --source root (or optional citation path with --file)"}
          :container-kind {:ref "<kind>" :coerce :string :desc "Markdown container kind (heading_section|paragraph|list_item|blockquote|fenced_code|table)"}
          :heading-path {:ref "<heading>" :coerce [:string] :desc "Markdown heading path segment (repeatable)"}
          :index {:ref "<N>" :coerce :long :desc "0-based Markdown container index"}
          :lang {:ref "<lang>" :coerce :string :desc "Fenced code block language filter"}
          :container-occurrence {:ref "<N>" :coerce :long :desc "1-based container occurrence"}
          :html-selector {:ref "<css>" :coerce :string :desc "Standard CSS selector for html_element container"}
          :exclude {:ref "<css>" :coerce [:string] :desc "Standard CSS selector for excluded descendant widget (repeatable)"}
          :inherit-exclude {:coerce :boolean :desc "Inherit policy html_exclude selectors (pass --no-inherit-exclude or --inherit-exclude=false to opt out)"}
          :json-pointer {:ref "<ptr>" :coerce :string :desc "RFC 6901 JSON Pointer for json_pointer container"}
          :output-scope-file {:ref "<file>" :coerce :string :desc "YAML or JSON file declaring an output_scope map"}
          :scope-columns {:ref "<col>" :coerce [:string] :desc "1-based column index or header name for columns output_scope (repeatable or comma-separated)"}
          :scope-delimiter {:ref "<char|whitespace>" :coerce :string :desc "Delimiter for columns output_scope (default whitespace)"}
          :scope-header-row {:ref "<true|false|N>" :coerce :string :desc "Header row for columns output_scope (true, false, or 1-based row number)"}
          :scope-key-column {:ref "<col>" :coerce :string :desc "1-based index or header name for columns row filtering"}
          :scope-row-key {:ref "<value>" :coerce :string :desc "Exact literal row key value for columns row filtering"}
          :scope-join {:ref "<space|tab>" :coerce :string :desc "Column joiner for columns output_scope (default space)"}
          :scope-start {:ref "<marker>" :coerce :string :desc "Start marker for border_section output_scope"}
          :scope-end {:ref "<marker>" :coerce :string :desc "End marker for border_section output_scope"}
          :scope-prefix {:ref "<text>" :coerce :string :desc "Optional left border for border_section output_scope"}
          :scope-suffix {:ref "<text>" :coerce :string :desc "Optional right border for border_section output_scope"}
          :scope-occurrence {:ref "<N>" :coerce :long :desc "1-based occurrence for border_section output_scope"}
          :exact {:ref "<text>" :coerce :string :desc "Exact quoted substring to pin"}
          :start {:ref "<text>" :coerce :string :desc "Start border for border span"}
          :end {:ref "<text>" :coerce :string :desc "End border for border span"}
          :prefix {:ref "<text>" :coerce :string :desc "Optional left border context"}
          :suffix {:ref "<text>" :coerce :string :desc "Optional right border context"}
          :occurrence {:ref "<N>" :coerce :long :desc "1-based span occurrence"}
          :match-mode {:ref "<raw_markdown|rendered_text>" :coerce :string :desc "Span match mode"}
          :mode {:ref "<cite|transclude|diverge|absence>" :coerce :string :default "cite" :desc "Citation mode"}
          :auto-borders {:coerce :boolean :desc "Derive minimal surrogate-safe prefix/suffix borders (requires --occurrence)"}
          :list-containers {:coerce :boolean :desc "List addressable containers or matched HTML occurrences"}
          :preview {:coerce :boolean :desc "Preview extracted minimal kernel and digests"}
          :format yaml-format-opt}))

(defn- resolve-cli-drift-flag
  [opts raw-project cli-key config-key default-val]
  (let [cfg-str (name config-key)]
    (cond
      (contains? opts cli-key) (boolean (get opts cli-key))
      (some? (get-in raw-project [:defaults :drift config-key]))
      (boolean (get-in raw-project [:defaults :drift config-key]))
      (some? (get-in raw-project [:defaults "drift" cfg-str]))
      (boolean (get-in raw-project [:defaults "drift" cfg-str]))
      :else (boolean default-val))))

(defn- resolve-cli-strict
  [opts raw-project]
  (resolve-cli-drift-flag opts raw-project :strict :strict false))

(defn- resolve-cli-show-suppressed
  [opts raw-project]
  (resolve-cli-drift-flag opts raw-project :show-suppressed :show_suppressed
                          (:show_suppressed (defaults/section :drift))))

(defn- resolve-cli-show-private
  [opts raw-project]
  (cond
    (contains? opts :show-private) (boolean (:show-private opts))
    (some? (get-in raw-project [:defaults :privacy :show_private]))
    (boolean (get-in raw-project [:defaults :privacy :show_private]))
    (some? (get-in raw-project [:defaults "privacy" "show_private"]))
    (boolean (get-in raw-project [:defaults "privacy" "show_private"]))
    :else (boolean (:show_private (defaults/section :privacy)))))

(defn- assoc-cli-show-private
  [api-opts cli-opts]
  (let [with-priv (if (contains? cli-opts :show-private)
                    (assoc api-opts :show-private (boolean (:show-private cli-opts)))
                    api-opts)]
    (if-let [fe (:frontend cli-opts)]
      (assoc with-priv :frontend (keyword fe))
      with-priv)))

(defn- with-cli-parsers
  [cli-opts project-defaults f]
  (let [user-specs (or (parser-worker/load-user-parser-workers) {})
        cli-specs-res (result/collect
                       (map parser-worker/parse-cli-worker-spec
                            (or (:parser-worker cli-opts) [])))]
    (if (result/err? cli-specs-res)
      cli-specs-res
      (let [merged-specs (merge user-specs (into {} (:value cli-specs-res)))]
        (if (empty? merged-specs)
          (f nil)
          (let [cfg-res (defaults/resolve-config project-defaults)
                pw-cfg (when (result/ok? cfg-res) (:parser_worker (:value cfg-res)))
                workers-res (parser-worker/open-workers
                             merged-specs
                             (medley/assoc-some {}
                                                :timeout-seconds (:timeout_seconds pw-cfg)
                                                :max-frame-bytes (:max_frame_bytes pw-cfg)))]
            (if (result/err? workers-res)
              workers-res
              (let [workers (:value workers-res)]
                (try
                  (f workers)
                  (finally
                    (parser-worker/close-workers! workers)))))))))))

(defn- load-project-and-sources
  [opts need-inventory?]
  (let [file-opts {:config (:config opts)
                   :sources (:sources opts)
                   :citations (:citations opts)
                   :document (:document opts)
                   :ledgers (:ledger opts)
                   :lock (:lock opts)
                   :watch (:watch opts)}
        has-explicit-files? (boolean (or (:config opts) (:sources opts) (:citations opts)
                                         (:document opts) (seq (:ledger opts))
                                         (:lock opts) (:watch opts)))]
    (result/let-ok [_ (if-let [fe (:frontend opts)]
                        (frontend/lookup-frontend (frontend/resolve-frontends {}) (keyword fe))
                        (result/ok nil))
                    project-dir (fs/discover-project-dir (:project opts)
                                                         {:base-dir *working-dir*
                                                          :required? true
                                                          :has-explicit-files? has-explicit-files?})
                    raw-project (fs/read-project-dir project-dir file-opts)
                    :let [include-inventory? (and need-inventory?
                                                  (or (contains? (:raw-files raw-project) "watch.yaml")
                                                      (boolean (seq (:watch raw-project)))))
                          snaps-dir (or (get-in raw-project [:defaults :project :snapshots_dir])
                                        (get-in raw-project [:defaults "project" "snapshots_dir"])
                                        (:snapshots_dir (defaults/section :project))
                                        "snapshots")
                          max-bytes (or (get-in raw-project [:defaults :limits :max_file_bytes])
                                        (get-in raw-project [:defaults "limits" "max_file_bytes"]))]
                    explicit-res
                    (if (seq (:source opts))
                      (sources/open-source-store (:source opts)
                                                 {:allowed-store-roots (:allow-store-root opts)
                                                  :max-file-bytes max-bytes
                                                  :include-inventory? include-inventory?})
                      (result/ok {:source-store nil :inventory {}}))
                    snap-res
                    (sources/open-snapshot-store project-dir
                                                 {:snapshots-dir snaps-dir
                                                  :allowed-store-roots (:allow-store-root opts)
                                                  :max-file-bytes max-bytes
                                                  :include-inventory? false})]
      (result/ok {:raw-project raw-project
                  :project-dir project-dir
                  :source-store (sources/compose-source-stores (:source-store explicit-res)
                                                               (:source-store snap-res))
                  :source-inventory (merge (:inventory snap-res) (:inventory explicit-res))}))))

(defn- handle-verify
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project source-store source-inventory]}
                   (load-project-and-sources opts true)
                   :let [show-suppressed? (resolve-cli-show-suppressed opts raw-project)]
                   v (with-cli-parsers opts (:defaults raw-project)
                       (fn [workers]
                         (api/verify raw-project
                                     (-> {:strict? (resolve-cli-strict opts raw-project)
                                          :skip-drift? (boolean (:graph-only opts))
                                          :public-only? (boolean (:public-only opts))
                                          :show-suppressed? show-suppressed?
                                          :no-suppress? (boolean (:no-suppress opts))
                                          :source-store source-store
                                          :source-inventory source-inventory}
                                         (assoc-cli-show-private opts)
                                         (medley/assoc-some
                                          :parsers workers
                                          :full-audit (when (:full-audit opts) true)
                                          :as-of (:as-of opts)
                                          :target-release (:target-release opts))))))]
     (result/ok {:v v :show-suppressed? show-suppressed?}))
   (fn [{:keys [v show-suppressed?]}]
     {:exit (:exit_code v)
      :out (if (= "json" fmt) (cli-fmt/format-json v) (cli-fmt/human-verify v show-suppressed?))
      :err ""})))

(defn- build-error-response
  [fmt errs]
  (if (some #(= :compose/missing-synth-output (:code %)) errs)
    (merge {:exit exit-check-failed} (cli-fmt/format-error-output fmt errs))
    (error-response fmt errs)))

(defn- handle-build
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project source-store]} (load-project-and-sources opts false)
                   build-val (with-cli-parsers opts (:defaults raw-project)
                               (fn [workers]
                                 (api/build raw-project
                                            (-> {:source-store source-store
                                                 :require-synth? true}
                                                (assoc-cli-show-private opts)
                                                (medley/assoc-some
                                                 :parsers workers
                                                 :strict? (when (contains? opts :strict) (boolean (:strict opts)))
                                                 :as-of (:as-of opts)
                                                 :target-release (:target-release opts))))))]
     (result/ok (:files build-val)))
   (fn [files]
     (check-or-write-outputs opts fmt (:out opts) files
                             {:check-ok "build --check: OK\n"
                              :check-fail "build --check: OUT OF DATE\n"
                              :write-human-fn cli-fmt/human-build-write}))
   build-error-response))

(defn- handle-drift
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project source-store source-inventory]}
                   (load-project-and-sources opts true)
                   :let [strict? (resolve-cli-strict opts raw-project)
                         show-suppressed? (resolve-cli-show-suppressed opts raw-project)]
                   report (with-cli-parsers opts (:defaults raw-project)
                            (fn [workers]
                              (api/drift raw-project
                                         (-> {:strict? strict?
                                              :show-suppressed? show-suppressed?
                                              :no-suppress? (boolean (:no-suppress opts))
                                              :source-store source-store
                                              :source-inventory source-inventory}
                                             (assoc-cli-show-private opts)
                                             (medley/assoc-some
                                              :parsers workers
                                              :full-audit (when (:full-audit opts) true))))))]
     (result/ok {:report report :show-suppressed? show-suppressed?}))
   (fn [{:keys [report show-suppressed?]}]
     (let [failed? (or (pos? (get-in report [:summary :failed] 0))
                       (and (:strict report)
                            (pos? (get-in report [:summary :watch_gaps] 0))))]
       {:exit (if failed? exit-check-failed exit-ok)
        :out (if (= "json" fmt) (cli-fmt/format-json report) (cli-fmt/human-drift report show-suppressed?))
        :err ""}))))

(defn- handle-recover
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project source-store]} (load-project-and-sources opts false)]
     (with-cli-parsers opts (:defaults raw-project)
       (fn [workers]
         (api/recover raw-project
                      (-> {:source-store source-store}
                          (assoc-cli-show-private opts)
                          (medley/assoc-some :parsers workers))))))
   (fn [v]
     {:exit exit-ok
      :out (if (= "json" fmt) (cli-fmt/format-json v) (cli-fmt/human-recover v))
      :err ""})))

(defn- handle-synth
  [cmd-argv opts fmt]
  (if (and (:check opts) (:write opts))
    (error-response fmt [(result/error :cli/conflicting-flags
                                       "Specify either --check or --write, not both")])
    (result->cli-response
     fmt
     (result/let-ok [{:keys [raw-project source-store]} (load-project-and-sources opts false)
                     :let [common-opts (assoc-cli-show-private {:source-store source-store
                                                                :node-ids (:node opts)}
                                                               opts)]]
       (if (:write opts)
         (result/let-ok [valid-argv (synth-cmd/validate-argv (or cmd-argv (synth-cmd/load-user-synth-cmd)))
                         :let [cfg-res (defaults/resolve-config (:defaults raw-project))
                               synth-cfg (when (result/ok? cfg-res) (:synthesis (:value cfg-res)))
                               runner (synth-cmd/make-runner
                                       valid-argv
                                       (medley/assoc-some {}
                                                          :timeout-seconds (:timeout_seconds synth-cfg)
                                                          :max-stdout-bytes (:max_stdout_bytes synth-cfg)))]
                         lock-val (api/synth-lock raw-project
                                                  (assoc common-opts
                                                         :synthesizer runner
                                                         :force? (boolean (:force opts))))
                         :let [lock-p (bfs/path (:lock-path raw-project))
                               parent-dir (or (some-> (bfs/parent lock-p) str) ".")
                               filename (bfs/file-name lock-p)]
                         _ (fs/write-outputs-atomically! parent-dir {filename (:lock-json lock-val)})]
           (result/ok {:mode :write :val lock-val}))
         (result/map-ok (api/synth-plan raw-project common-opts)
                        #(hash-map :mode :plan :val %))))
     (fn [{:keys [mode val]}]
       (if (= :write mode)
         {:exit exit-ok
          :out (if (= "json" fmt)
                 (cli-fmt/format-json (select-keys val [:updated_ids :reused_ids :lock]))
                 (cli-fmt/human-synth-write val))
          :err ""}
         {:exit (if (:up_to_date? val) exit-ok exit-check-failed)
          :out (if (= "json" fmt) (cli-fmt/format-json val) (cli-fmt/human-synth-plan val))
          :err ""})))))

(defn- handle-pairs
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project]} (load-project-and-sources opts false)
                   res (api/pairs raw-project (assoc-cli-show-private {} opts))]
     (result/ok {:res res
                 :show-private? (resolve-cli-show-private opts raw-project)}))
   (fn [{:keys [res show-private?]}]
     {:exit exit-ok
      :out (if (= "json" fmt)
             (cli-fmt/format-json res)
             (cli-fmt/human-pairs res show-private?))
      :err ""})))

(defn- handle-provenance
  [opts fmt]
  (let [query-kw (keyword (:query opts))]
    (result->cli-response
     fmt
     (result/let-ok [{:keys [raw-project]} (load-project-and-sources opts false)]
       (api/provenance raw-project
                       (-> {:query query-kw}
                           (assoc-cli-show-private opts)
                           (medley/assoc-some :target (:target opts)))))
     (fn [v]
       {:exit exit-ok
        :out (cli-fmt/format-provenance query-kw fmt v)
        :err ""}))))

(defn- split-output-file-target
  [out-path]
  (if (or (not (string? out-path)) (string/blank? out-path))
    (result/err :cli/invalid-out "Output file path must be a non-empty file path")
    (let [p (bfs/path out-path)
          file-name (bfs/file-name p)]
      (cond
        (or (string/blank? file-name)
            (contains? #{"." ".."} file-name))
        (result/err :cli/invalid-out
                    (str "Output path must name a file, not a directory: " out-path))

        (bfs/directory? p)
        (result/err :cli/invalid-out
                    (str "Output path is an existing directory: " out-path))

        :else
        (result/ok {:parent-dir (or (some-> (bfs/parent p) str) ".")
                    :filename file-name})))))

(defn- handle-schema-export
  [opts _fmt]
  (let [schemas (:value (api/export-schemas))]
    (if-let [out-dir (:out opts)]
      (result->cli-response
       "human"
       (fs/write-outputs-atomically! out-dir schemas)
       (fn [wr]
         {:exit exit-ok
          :out (str "Exported " (count schemas) " schemas to " (:out-dir wr) "\n")
          :err ""}))
      {:exit exit-ok
       :out (cli-fmt/format-json schemas)
       :err ""})))

(defn- handle-schema-bundle
  [opts fmt]
  (if (and (:check opts) (string/blank? (:out opts)))
    (error-response fmt [(result/error :cli/missing-out
                                       "schema bundle --check requires --out <bundled.json>")])
    (let [closure-mode (if (:open-allof opts)
                         :unevaluated-properties
                         :additional-properties)]
      (result->cli-response
       fmt
       (result/let-ok [raw-schema (read-yaml-or-json-file (:input opts))
                       {:keys [json]} (api/bundle-schema raw-schema {:closure-mode closure-mode})
                       target (if-let [out-path (:out opts)]
                                (split-output-file-target out-path)
                                (result/ok nil))]
         (result/ok {:bundled-json json :target target}))
       (fn [{:keys [bundled-json target]}]
         (if target
           (check-or-write-outputs opts fmt (:parent-dir target) {(:filename target) bundled-json}
                                   {:check-ok "schema bundle --check: OK\n"
                                    :check-fail "schema bundle --check: OUT OF DATE\n"
                                    :write-human-fn (fn [_] (str "Bundled schema to " (:out opts) "\n"))})
           {:exit exit-ok
            :out bundled-json
            :err ""}))))))

(def ^:private pin-match-failure-codes
  #{:anchor/missing-container
    :anchor/ambiguous-container
    :anchor/missing-span
    :anchor/ambiguous-span
    :anchor/border-mismatch
    :scope/missing-border
    :scope/ambiguous-border
    :scope/border-mismatch
    :scope/row-not-found
    :pin/auto-borders-ambiguous})

(defn- pin-error-response
  [fmt errors]
  (let [exit (if (and (seq errors)
                      (every? #(contains? pin-match-failure-codes (:code %)) errors))
               exit-check-failed
               exit-usage-or-io)]
    (merge {:exit exit}
           (cli-fmt/format-error-output fmt errors))))

(defn- parse-column-token
  [raw]
  (let [s (string/trim (str raw))]
    (if (re-matches #"^[1-9][0-9]*$" s)
      (Long/parseLong s)
      s)))

(defn- parse-columns-flag
  [raw-cols]
  (->> raw-cols
       (mapcat #(string/split (str %) #"," -1))
       (map string/trim)
       (remove empty?)
       (mapv parse-column-token)))

(defn- parse-header-row-flag
  [raw]
  (cond
    (nil? raw) (result/ok nil)
    (or (true? raw) (= "true" raw)) (result/ok true)
    (or (false? raw) (= "false" raw)) (result/ok false)
    (and (integer? raw) (pos? raw)) (result/ok (long raw))
    (re-matches #"^[1-9][0-9]*$" (str raw)) (result/ok (Long/parseLong (str raw)))
    :else (result/err :cli/invalid-args
                      (str "Invalid --scope-header-row value (expected true, false, or 1-based positive integer): "
                           (pr-str raw)))))

(defn- build-pin-output-scope
  [opts]
  (let [has-file? (some? (:output-scope-file opts))
        has-cols? (boolean (or (seq (:scope-columns opts))
                               (some? (:scope-delimiter opts))
                               (some? (:scope-header-row opts))
                               (some? (:scope-key-column opts))
                               (some? (:scope-row-key opts))
                               (some? (:scope-join opts))))
        has-border? (or (some? (:scope-start opts))
                        (some? (:scope-end opts))
                        (some? (:scope-prefix opts))
                        (some? (:scope-suffix opts))
                        (some? (:scope-occurrence opts)))
        mode-count (count (filter true? [has-file? has-cols? has-border?]))]
    (cond
      (> mode-count 1)
      (result/err :cli/conflicting-flags
                  "Specify at most one output_scope mode (--output-scope-file, --scope-columns, or --scope-start/--scope-end)")

      has-file?
      (result/let-ok [raw (read-yaml-or-json-file (:output-scope-file opts))]
        (schema/validate :citena/OutputScope (schema/decode :citena/OutputScope raw)))

      has-cols?
      (let [cols (parse-columns-flag (:scope-columns opts))]
        (if (empty? cols)
          (result/err :cli/invalid-args "columns output_scope requires --scope-columns")
          (result/bind
           (parse-header-row-flag (:scope-header-row opts))
           (fn [hdr]
             (let [raw-delim (or (:scope-delimiter opts) "whitespace")
                   delim (if (= "whitespace" raw-delim) :whitespace raw-delim)
                   scope (medley/assoc-some {:kind :columns
                                             :delimiter delim
                                             :columns cols}
                                            :header_row hdr
                                            :key_column (some-> (:scope-key-column opts) parse-column-token)
                                            :row_key (:scope-row-key opts)
                                            :join (some-> (:scope-join opts) keyword))]
               (schema/validate :citena/OutputScope scope))))))

      has-border?
      (if (or (string/blank? (:scope-start opts))
              (string/blank? (:scope-end opts)))
        (result/err :cli/invalid-args
                    "border_section output_scope requires both --scope-start and --scope-end")
        (schema/validate :citena/OutputScope
                         (medley/assoc-some {:kind :border_section
                                             :start (:scope-start opts)
                                             :end (:scope-end opts)}
                                            :prefix (:scope-prefix opts)
                                            :suffix (:scope-suffix opts)
                                            :occurrence (:scope-occurrence opts))))

      :else
      (result/ok nil))))

(def ^:private markdown-container-kinds-str
  #{"heading_section" "paragraph" "list_item" "blockquote" "fenced_code" "table"})

(defn- build-pin-container
  [opts]
  (let [has-html? (some? (:html-selector opts))
        has-excl? (boolean (seq (:exclude opts)))
        has-inherit-flag? (contains? opts :inherit-exclude)
        has-json? (some? (:json-pointer opts))
        has-md? (boolean (or (some? (:container-kind opts))
                             (seq (:heading-path opts))
                             (some? (:index opts))
                             (some? (:lang opts))))
        list-mode? (boolean (:list-containers opts))
        mode-count (count (filter true? [(or has-html? has-excl? has-inherit-flag?) has-json? has-md?]))]
    (cond
      (> mode-count 1)
      (result/err :cli/conflicting-flags
                  "Specify at most one container mode (--html-selector, --json-pointer, or Markdown container flags)")

      (and has-excl? (not has-html?))
      (result/err :cli/invalid-args "--exclude requires --html-selector")

      (and has-inherit-flag? (not has-html?))
      (result/err :cli/invalid-args "--inherit-exclude requires --html-selector")

      has-html?
      (result/ok
       (medley/assoc-some {:kind :html_element
                           :selector (:html-selector opts)}
                          :exclude (when has-excl? (vec (:exclude opts)))
                          :inherit_exclude (when (false? (:inherit-exclude opts)) false)
                          :occurrence (:container-occurrence opts)))

      has-json?
      (if (some? (:container-occurrence opts))
        (result/err :cli/invalid-args "--container-occurrence is not supported with --json-pointer")
        (schema/validate :citena/Container {:kind :json_pointer
                                            :pointer (:json-pointer opts)}))

      has-md?
      (let [ck (:container-kind opts)]
        (cond
          (and (nil? ck) (not list-mode?))
          (result/err :cli/invalid-args
                      "Markdown container selectors require --container-kind")

          (and (some? ck) (not (contains? markdown-container-kinds-str ck)))
          (result/err :cli/invalid-args
                      (str "Invalid --container-kind (expected one of "
                           (string/join ", " (sort markdown-container-kinds-str)) "): " ck))

          :else
          (result/ok
           (medley/assoc-some {}
                              :kind (some-> ck keyword)
                              :heading_path (when (seq (:heading-path opts)) (vec (:heading-path opts)))
                              :index (:index opts)
                              :lang (:lang opts)
                              :occurrence (:container-occurrence opts)))))

      (some? (:container-occurrence opts))
      (result/err :cli/invalid-args
                  "--container-occurrence requires --html-selector or --container-kind")

      :else
      (result/ok nil))))

(defn- build-pin-span
  [opts]
  (let [span (medley/assoc-some {}
                                :exact (:exact opts)
                                :start (:start opts)
                                :end (:end opts)
                                :prefix (:prefix opts)
                                :suffix (:suffix opts)
                                :occurrence (:occurrence opts)
                                :match_mode (some-> (:match-mode opts) keyword))]
    (when (seq span)
      span)))

(defn- load-pin-policy-inputs
  [opts]
  (result/let-ok [cfg (if-let [cfg-path (:config opts)]
                        (result/bind (fs/read-yaml-file cfg-path)
                                     #(defaults/resolve-config %))
                        (result/ok nil))
                  sources-catalog (if-let [sources-path (:sources opts)]
                                    (if (string/blank? (:source-id opts))
                                      (result/err :cli/missing-source-id
                                                  "citena pin with --sources requires --source-id <ID>")
                                      (result/let-ok [raw (fs/read-yaml-file sources-path)]
                                        (result/map-error-path
                                         (schema/validate :citena/SourcesCatalog
                                                          (schema/decode :citena/SourcesCatalog raw))
                                         [:sources])))
                                    (result/ok nil))]
    (result/ok {:sources-catalog sources-catalog
                :base-profiles (get-in cfg [:drift :profiles])
                :max-ignore-span-chars (get-in cfg [:limits :max_ignore_span_chars])})))

(defn- load-pin-source-bytes
  [opts inspect-only? sources-catalog run-capture-fn]
  (let [has-file? (some? (:file opts))
        has-source? (boolean (seq (:source opts)))
        has-url? (some? (:url opts))
        source-modes (count (filter true? [has-file? has-source? has-url?]))
        catalog-entry (when (and sources-catalog (some? (:source-id opts)))
                        (get-in sources-catalog [:sources (:source-id opts)]))]
    (cond
      (> source-modes 1)
      (result/err :cli/conflicting-flags
                  "Specify exactly one of --file, --source, or --url")

      (zero? source-modes)
      (result/err :cli/missing-source
                  "citena pin requires --file <PATH>, --source <ID=DIR> --source-id <ID> --path <RELPATH>, or --url <URL> --out <DIR>")

      has-url?
      (if (string/blank? (:out opts))
        (result/err :cli/missing-out
                    "citena pin --url requires --out <dir>")
        (result/map-ok
         (run-capture-fn opts)
         (fn [cap]
           {:bytes (:bytes cap)
            :source-id (or (when-not (string/blank? (:source-id opts)) (:source-id opts))
                           (:source_id cap))
            :path (:path cap)
            :capture (dissoc cap :bytes)})))

      has-file?
      (if (and (not inspect-only?) (string/blank? (:source-id opts)))
        (result/err :cli/missing-source-id
                    "Citation pinning with --file requires --source-id <ID> (omit --source-id only with --list-containers or --preview)")
        (result/map-ok
         (fs/read-utf8-file (:file opts))
         (fn [^String text]
           {:bytes (.getBytes text java.nio.charset.StandardCharsets/UTF_8)
            :source-id (:source-id opts)
            :path (:path opts)})))

      :else
      (let [sid (:source-id opts)
            rel-path (or (:path opts)
                         (:path catalog-entry)
                         (get-in catalog-entry [:witness :path]))]
        (cond
          (string/blank? sid)
          (result/err :cli/missing-source-id
                      "citena pin with --source requires --source-id <ID>")

          (string/blank? rel-path)
          (result/err :cli/missing-path
                      "citena pin with --source requires --path <RELPATH>")

          :else
          (result/bind
           (sources/open-source-store (:source opts)
                                      {:allowed-store-roots (:allow-store-root opts)
                                       :include-inventory? false})
           (fn [{:keys [source-store roots]}]
             (if-not (contains? roots sid)
               (result/err :cli/unknown-source-id
                           (str "Source ID " (pr-str sid) " was not mounted via --source"))
               (let [raw-bytes (source-store {:source-id sid :path rel-path})]
                 (if (nil? raw-bytes)
                   (result/err :fs/not-found
                               (str "Source file not found under --source " sid ": " rel-path))
                   (result/ok {:bytes raw-bytes
                               :source-id sid
                               :path rel-path})))))))))))

(defn- read-project-defaults-for-cli
  [opts]
  (if-let [cfg-path (:config opts)]
    (fs/read-yaml-file cfg-path {:key-fn keyword})
    (result/bind
     (fs/discover-project-dir (:project opts) {:base-dir *working-dir* :required? false})
     (fn [dir]
       (let [candidate (str (bfs/path dir "citena.yaml"))]
         (if (bfs/exists? candidate)
           (fs/read-yaml-file candidate {:key-fn keyword})
           (result/ok nil)))))))

(defn- read-user-routes-and-providers-for-cli
  [opts]
  (if-let [ucfg-path (:user-config opts)]
    (result/map-ok (fs/read-yaml-file ucfg-path {:key-fn keyword})
                   (fn [cfg]
                     {:user-routes (:routes cfg)
                      :user-providers (:providers cfg)
                      :user-config-path ucfg-path}))
    (let [cfg (proc/load-user-config)]
      (result/ok {:user-routes (:routes cfg)
                  :user-providers (:providers cfg)}))))

(defn- run-capture-for-cli
  [opts]
  (let [url (:url opts)]
    (if (or (nil? url) (string/blank? url))
      (result/err :cli/missing-url "snapshot capture requires a <url> argument" [:url])
      (result/let-ok [proj-defaults (read-project-defaults-for-cli opts)
                      {:keys [user-routes user-providers user-config-path]}
                      (read-user-routes-and-providers-for-cli opts)
                      cli-cap-pairs (result/collect
                                     (map capture-cmd/parse-cli-capture-cmd-spec
                                          (or (:capture-cmd opts) [])))]
        (capture-cmd/capture-url!
         url
         (:out opts)
         (medley/assoc-some {:capture-cmds (into {} cli-cap-pairs)
                             :env-allowlist (vec (or (:env-allow opts) []))
                             :show-private (boolean (:show-private opts))}
                            :source-id (:source-id opts)
                            :project-defaults proj-defaults
                            :user-routes user-routes
                            :user-providers user-providers
                            :user-config-path user-config-path))))))

(defn- handle-snapshot-capture
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [cap (run-capture-for-cli opts)]
     (let [public-cap (dissoc cap :bytes)]
       (if (= "json" fmt)
         (result/ok (cli-fmt/format-json public-cap))
         (result/map-ok (yaml/emit-string (:source_entry public-cap))
                        #(if (= "human" fmt) (cli-fmt/human-capture-result public-cap %) %)))))
   (fn [out-str]
     {:exit exit-ok :out out-str :err ""})))

(defn- handle-pin
  [opts fmt]
  (if (and (:list-containers opts) (:preview opts))
    (error-response fmt [(result/error :cli/conflicting-flags
                                       "Specify either --list-containers or --preview, not both")])
    (let [inspect-only? (boolean (or (:list-containers opts) (:preview opts)))]
      (result->cli-response
       fmt
       (result/let-ok [{:keys [sources-catalog base-profiles max-ignore-span-chars]}
                       (load-pin-policy-inputs opts)
                       {:keys [bytes source-id path capture]}
                       (load-pin-source-bytes opts inspect-only? sources-catalog run-capture-for-cli)
                       [output-scope container]
                       (result/collect [(build-pin-output-scope opts)
                                        (build-pin-container opts)])
                       :let [policy-opts (medley/assoc-some {}
                                                            :sources-catalog sources-catalog
                                                            :source-id source-id
                                                            :base-profiles base-profiles
                                                            :max-ignore-span-chars max-ignore-span-chars)]]
         (with-cli-parsers opts nil
           (fn [workers]
             (let [eff-policy-opts (medley/assoc-some policy-opts :parsers workers)]
               (if inspect-only?
                 (result/let-ok [insp-val (api/inspect-source
                                           bytes
                                           (merge eff-policy-opts
                                                  (medley/assoc-some
                                                   {:list-containers? (boolean (:list-containers opts))
                                                    :preview? (boolean (:preview opts))}
                                                   :output_scope output-scope
                                                   :container container
                                                   :match_mode (some-> (:match-mode opts) keyword))))]
                   (case fmt
                     "json" (result/ok (cli-fmt/format-json (medley/assoc-some insp-val :capture capture)))
                     "human" (result/ok (cli-fmt/human-pin-inspect insp-val))
                     (yaml/emit-string insp-val)))
                 (result/let-ok [pin-val (api/pin
                                          bytes
                                          (medley/assoc-some {:source_id source-id
                                                              :mode (keyword (:mode opts))
                                                              :auto-borders (boolean (:auto-borders opts))}
                                                             :path path
                                                             :output_scope output-scope
                                                             :container container
                                                             :span (build-pin-span opts))
                                          eff-policy-opts)]
                   (if (= "json" fmt)
                     (result/ok (cli-fmt/format-json (medley/assoc-some pin-val :capture capture)))
                     (result/map-ok (yaml/emit-string (:citation pin-val))
                                    #(if (= "human" fmt) (cli-fmt/human-pin-result pin-val %) %)))))))))
       (fn [out-str]
         {:exit exit-ok :out out-str :err ""})
       pin-error-response))))

(defn- snapshot-error-response
  [fmt errors]
  (merge {:exit exit-usage-or-io}
         (cli-fmt/format-error-output fmt errors)))

(defn- handle-snapshot-check
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [rel-path (if (some? (:path opts))
                              (sources/validate-relative-path (:path opts))
                              (result/ok nil))
                   {:keys [raw-project source-store]} (load-project-and-sources opts false)
                   cfg (defaults/resolve-config (:defaults raw-project))
                   cand-bytes (sources/read-candidate-bytes
                               (:candidate opts)
                               {:allowed-store-roots (:allow-store-root opts)
                                :max-file-bytes (get-in cfg [:limits :max_file_bytes])})]
     (api/check-snapshot
      raw-project
      cand-bytes
      (-> {:source-id (:source-id opts)
           :kernel-only? (boolean (:kernel-only opts))
           :source-store source-store}
          (assoc-cli-show-private opts)
          (medley/assoc-some :path rel-path))))
   (fn [report]
     {:exit (if (:should_update report) exit-check-failed exit-ok)
      :out (if (= "json" fmt)
             (cli-fmt/format-json report)
             (cli-fmt/human-snapshot-check report))
      :err ""})
   snapshot-error-response))

(defn- resolve-snapshots-root-dir
  [project-dir raw-project]
  (let [snaps-sub (or (get-in raw-project [:defaults :project :snapshots_dir])
                      (get-in raw-project [:defaults "project" "snapshots_dir"])
                      (:snapshots_dir (defaults/section :project))
                      "snapshots")]
    (result/map-ok
     (sources/validate-relative-path snaps-sub)
     #(str (bfs/path project-dir %)))))

(defn- handle-snapshot-fetch
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project project-dir]} (load-project-and-sources opts false)
                   loaded (api/load-project raw-project (assoc-cli-show-private {} opts))
                   :let [sid (:source-id opts)
                         source-entry (get (:sources loaded) sid)]
                   _ (if (some? source-entry)
                       (result/ok nil)
                       (result/err :snapshot/unknown-source
                                   (str "Unknown source_id: " sid)
                                   [:source_id]))
                   snaps-root (resolve-snapshots-root-dir project-dir raw-project)
                   {:keys [user-routes user-providers user-config-path]}
                   (read-user-routes-and-providers-for-cli opts)
                   cli-cap-pairs (result/collect
                                  (map capture-cmd/parse-cli-capture-cmd-spec
                                       (or (:capture-cmd opts) [])))]
     (with-cli-parsers opts (:defaults raw-project)
       (fn [workers]
         (capture-cmd/fetch-source!
          sid
          source-entry
          snaps-root
          (medley/assoc-some {:capture-cmds (into {} cli-cap-pairs)
                              :env-allowlist (vec (or (:env-allow opts) []))
                              :show-private (boolean (:show-private opts))}
                             :project-defaults (:defaults raw-project)
                             :user-routes user-routes
                             :user-providers user-providers
                             :user-config-path user-config-path
                             :parsers workers)))))
   (fn [res]
     {:exit exit-ok
      :out (if (= "json" fmt)
             (cli-fmt/format-json res)
             (cli-fmt/human-snapshot-fetch res))
      :err ""})
   snapshot-error-response))

(defn- handle-snapshot-refresh
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [{:keys [raw-project project-dir source-store]} (load-project-and-sources opts false)
                   loaded (api/load-project raw-project (assoc-cli-show-private {} opts))
                   snaps-root (resolve-snapshots-root-dir project-dir raw-project)
                   {:keys [user-routes user-providers user-config-path]}
                   (read-user-routes-and-providers-for-cli opts)
                   cli-cap-pairs (result/collect
                                  (map capture-cmd/parse-cli-capture-cmd-spec
                                       (or (:capture-cmd opts) [])))
                   :let [sources-map (:sources loaded)
                         requested-sid (:source-id opts)
                         target-ids (if (some? requested-sid)
                                      [requested-sid]
                                      (->> sources-map
                                           (keep (fn [[sid entry]] (when (:snapshot entry) sid)))
                                           sort
                                           vec))]
                   _ (if (and (some? requested-sid) (not (contains? sources-map requested-sid)))
                       (result/err :snapshot/unknown-source
                                   (str "Unknown source_id: " requested-sid)
                                   [:source_id])
                       (result/ok nil))]
     (with-cli-parsers opts (:defaults raw-project)
       (fn [workers]
         (let [cap-opts (medley/assoc-some {:capture-cmds (into {} cli-cap-pairs)
                                            :env-allowlist (vec (or (:env-allow opts) []))
                                            :show-private (boolean (:show-private opts))}
                                           :project-defaults (:defaults raw-project)
                                           :user-routes user-routes
                                           :user-providers user-providers
                                           :user-config-path user-config-path
                                           :parsers workers)
               force? (boolean (:force opts))
               kernel-only? (boolean (:kernel-only opts))]
           (result/map-ok
            (result/collect
             (map (fn [sid]
                    (let [entry (get sources-map sid)]
                      (result/let-ok [acq (capture-cmd/acquire-source-bytes sid entry cap-opts)
                                      chk (api/check-snapshot
                                           loaded
                                           (:upstream_bytes acq)
                                           (-> {:source-id sid
                                                :kernel-only? kernel-only?
                                                :source-store source-store}
                                               (assoc-cli-show-private opts)
                                               (medley/assoc-some :parsers workers)))
                                      :let [verdict (:verdict chk)
                                            should-write? (or force? (= :kernel_changed verdict))]
                                      action (if should-write?
                                               (result/map-ok
                                                (fs/write-bytes-atomically! snaps-root {(:path acq) (:bytes acq)})
                                                #(if (seq (:written %)) :written :unchanged))
                                               (result/ok :skipped))]
                        (result/ok (medley/assoc-some
                                    {:source_id sid
                                     :provider (:provider acq)
                                     :path (:path acq)
                                     :mode (:mode acq)
                                     :verdict verdict
                                     :should_update (:should_update chk)
                                     :action action
                                     :sha256 (:sha256 acq)
                                     :changed (not= (:sha256 acq) (:previous_sha256 acq))}
                                    :previous_sha256 (:previous_sha256 acq)
                                    :upstream_sha256 (when (= :excerpt (:mode acq))
                                                       (:upstream_sha256 acq)))))))
                  target-ids))
            (fn [items]
              (let [counts (frequencies (map :action items))]
                {:schema_version 1
                 :snapshots_dir snaps-root
                 :summary {:total (count items)
                           :written (get counts :written 0)
                           :unchanged (get counts :unchanged 0)
                           :skipped (get counts :skipped 0)}
                 :results (vec items)})))))))
   (fn [report]
     {:exit exit-ok
      :out (if (= "json" fmt)
             (cli-fmt/format-json report)
             (cli-fmt/human-snapshot-refresh report))
      :err ""})
   snapshot-error-response))

(defn- read-project-routes-for-cli
  [opts]
  (result/bind
   (if-let [cfg-path (:config opts)]
     (result/ok cfg-path)
     (result/map-ok
      (fs/discover-project-dir (:project opts) {:base-dir *working-dir* :required? false})
      (fn [dir]
        (let [candidate (str (bfs/path dir "citena.yaml"))]
          (when (bfs/exists? candidate) candidate)))))
   (fn [cfg-path]
     (if (nil? cfg-path)
       (result/ok nil)
       (result/bind (fs/read-yaml-file cfg-path {:key-fn keyword})
                    (fn [raw-cfg]
                      (result/map-ok (defaults/validate-override raw-cfg) :routes)))))))

(defn- read-user-routes-for-cli
  [opts]
  (if-let [ucfg-path (:user-config opts)]
    (result/map-ok (fs/read-yaml-file ucfg-path {:key-fn keyword}) :routes)
    (result/ok (:routes (proc/load-user-config)))))

(defn- handle-route
  [opts fmt]
  (let [url (:url opts)]
    (if (or (nil? url) (string/blank? url))
      (error-response fmt [(result/error :cli/missing-url "route requires a <url> argument" [:url])])
      (result->cli-response
       fmt
       (result/let-ok [user-routes (read-user-routes-for-cli opts)
                       project-routes (read-project-routes-for-cli opts)]
         (api/route-url url
                        (medley/assoc-some
                         {:show-private (boolean (:show-private opts))}
                         :user-routes user-routes
                         :project-routes project-routes)))
       (fn [matched]
         {:exit exit-ok
          :out (if (= "json" fmt)
                 (cli-fmt/format-json matched)
                 (cli-fmt/human-route matched))
          :err ""})))))

(defn- wrap-command
  ([handler-fn]
   (wrap-command handler-fn error-response))
  ([handler-fn err-resp-fn]
   (fn [{:keys [opts]}]
     (let [fmt (or (:format opts) "human")]
       (try
         (handler-fn opts fmt)
         (catch clojure.lang.ExceptionInfo ex
           (if-let [err (:citena/containment-error (ex-data ex))]
             (err-resp-fn fmt [err])
             (err-resp-fn fmt [(result/error :cli/error (.getMessage ex))]))))))))

(defn- command-entry
  [cmds doc spec handler-fn & {:keys [err-resp-fn epilog args->opts]}]
  (let [order (conj (vec (sort-by name (keys spec))) :help)]
    (medley/assoc-some
     {:cmds cmds
      :doc doc
      :spec spec
      :order order
      :restrict true
      :fn (wrap-command handler-fn (or err-resp-fn error-response))}
     :args->opts args->opts
     :epilog epilog)))

(defn- command-table
  [synth-cmd-argv]
  [(command-entry
    ["verify"]
    "Verify graph, drift, watch gaps, synth.lock.json, and ledgers offline"
    (merge common-spec
           ledger-eval-spec
           drift-audit-spec
           {:strict {:coerce :boolean :desc "Escalate context_drift, watch gaps, unused witnesses, and inconclusive rows to exit 1"}
            :graph-only {:coerce :boolean :desc "Validate schemas, graph, watch gaps, and ledgers without citation drift"}
            :public-only {:coerce :boolean :desc "Reject local_file and non-public witnesses"}})
    handle-verify)
   (command-entry
    ["build"]
    "Compose and atomically emit output artifacts (or --check)"
    (merge common-spec
           ledger-eval-spec
           {:out {:ref "<dir>" :default "out" :desc "Output directory"}
            :strict {:coerce :boolean :desc "Escalate warnings during verification"}
            :check {:coerce :boolean :desc "Fail with exit 1 when output directory differs without writing"}})
    handle-build)
   (command-entry
    ["drift"]
    "Inspect 4-state citation drift and watch gaps"
    (merge common-spec drift-audit-spec)
    handle-drift)
   (command-entry
    ["recover"]
    "Propose non-mutating heuristic re-anchors"
    common-spec
    handle-recover)
   (command-entry
    ["pin"]
    "Inspect minimal kernels and emit verified YAML 1.2 or JSON citation snippets"
    pin-spec
    handle-pin
    :err-resp-fn pin-error-response)
   (command-entry
    ["route"]
    "Resolve a URL to a canonical provider and target template offline"
    (merge project-config-spec
           user-config-spec
           privacy-spec
           {:url {:ref "<url>" :coerce :string :desc "URL to route offline"}
            :format default-format-opt})
    handle-route
    :args->opts [:url])
   {:cmds ["snapshot"]
    :doc "Evaluate offline candidate snapshots or run explicit out-of-band capture, fetch, and refresh"}
   (command-entry
    ["snapshot" "check"]
    "Evaluate an offline candidate snapshot against scoped source kernels"
    (merge project-base-spec
           {:source-id (non-blank-required-spec "<ID>"
                                                "Target source_id from sources.yaml"
                                                "snapshot check requires --source-id <ID>")
            :path {:ref "<rel>" :coerce :string :desc "Relative source path (optional when inherited from SourceEntry)"}
            :candidate (non-blank-required-spec "<file>"
                                                "Offline candidate UTF-8 snapshot file to evaluate"
                                                "snapshot check requires --candidate <file>")
            :kernel-only {:coerce :boolean :desc "Gate updates strictly on Level 2/3 kernel changes (ignore outer_churn_only)"}})
    handle-snapshot-check
    :err-resp-fn snapshot-error-response)
   (command-entry
    ["snapshot" "capture"]
    "Out-of-band route and fetch a URL via an allowlisted capture plugin"
    (merge project-config-spec
           user-config-spec
           capture-plugin-spec
           privacy-spec
           {:url {:ref "<url>" :coerce :string :desc "URL to route and capture"}
            :out (non-blank-required-spec "<dir>"
                                          "Target directory for vendored canonical snapshot"
                                          "snapshot capture requires --out <dir>")
            :source-id {:ref "<id>" :coerce :string :desc "Optional source ID for capture metadata"}
            :format yaml-format-opt})
    handle-snapshot-capture
    :args->opts [:url])
   (command-entry
    ["snapshot" "fetch"]
    "Acquire a declared source snapshot via an allowlisted capture plugin into citena/snapshots/"
    (merge project-base-spec
           user-config-spec
           capture-plugin-spec
           {:source-id (non-blank-required-spec "<ID>"
                                                "Target source_id declared in sources.yaml"
                                                "snapshot fetch requires --source-id <ID>")})
    handle-snapshot-fetch
    :err-resp-fn snapshot-error-response)
   (command-entry
    ["snapshot" "refresh"]
    "Re-fetch and volatility-gate one or all snapshot-backed sources into citena/snapshots/"
    (merge project-base-spec
           user-config-spec
           capture-plugin-spec
           {:source-id {:ref "<ID>" :coerce :string :desc "Optional single source_id to refresh (default: all snapshot-backed sources)"}
            :force {:coerce :boolean :desc "Write snapshots even when verdict is identical or outer_churn_only"}
            :kernel-only {:coerce :boolean :desc "Gate updates strictly on Level 2/3 kernel changes"}})
    handle-snapshot-refresh
    :err-resp-fn snapshot-error-response)
   (command-entry
    ["synth"]
    "Plan/check synthesis lock or run explicit --cmd argv synthesizer"
    (merge common-spec
           {:check {:coerce :boolean :desc "Check synthesis lock freshness (default)"}
            :write {:coerce :boolean :desc "Run external synthesizer and update synth.lock.json"}
            :node {:ref "<ID>" :coerce [] :desc "Restrict synthesis to specified node IDs (repeatable)"}
            :force {:coerce :boolean :desc "Re-run even fresh synthesis nodes"}})
    (partial handle-synth synth-cmd-argv)
    :epilog "Trailing options: [--cmd ARGV...] (or --cmd=PROG ARGV...)")
   (command-entry
    ["pairs"]
    "Emit claim-versus-pinned-source review pairs"
    common-spec
    handle-pairs)
   (command-entry
    ["provenance"]
    "Query provenance report, clusters, frontier, or blast-radius"
    (merge common-spec
           {:query {:ref "<report|clusters|frontier|blast-radius>"
                    :default "report"
                    :desc "Provenance query kind"}
            :target {:ref "<ID>" :desc "Target ID or path for blast-radius"}})
    handle-provenance)
   {:cmds ["schema"]
    :doc "Export or bundle offline Draft 2020-12 JSON Schemas"}
   (command-entry
    ["schema" "export"]
    "Export authoritative offline Draft 2020-12 JSON Schemas"
    {:out {:ref "<dir>" :desc "Write exported schemas to directory"}}
    handle-schema-export)
   (command-entry
    ["schema" "bundle"]
    "Bundle offline urn:citena:schema: references into a self-contained JSON Schema"
    {:input (non-blank-required-spec "<file>"
                                     "Consumer Draft 2020-12 JSON or YAML schema template"
                                     "schema bundle requires --input <consumer-schema.json>")
     :out {:ref "<file>" :desc "Write bundled Draft 2020-12 JSON Schema to file (default stdout)"}
     :check {:coerce :boolean :desc "Exit 1 if --out differs from bundled output without writing"}
     :open-allof {:coerce :boolean :desc "Allow allOf extension of citena objects with unevaluatedProperties: false"}
     :format default-format-opt}
    handle-schema-bundle)])

(defn- render-help
  [{:keys [tree dispatch prog inherit]}]
  {:exit exit-ok
   :out (str (cli/format-command-help {:table tree
                                       :cmds dispatch
                                       :prog prog
                                       :inherit inherit})
             "\n")
   :err ""})

(def ^:private required-option-errors
  {[["snapshot" "capture"] :out]
   [:cli/missing-out "snapshot capture requires --out <dir>"]
   [["snapshot" "fetch"] :source-id]
   [:cli/missing-source-id "snapshot fetch requires --source-id <ID>"]
   [["schema" "bundle"] :input]
   [:cli/missing-input "schema bundle requires --input <consumer-schema.json>"]
   [["snapshot" "check"] :source-id]
   [:cli/missing-source-id "snapshot check requires --source-id <ID>"]
   [["snapshot" "check"] :candidate]
   [:cli/missing-candidate "snapshot check requires --candidate <file>"]})

(defn- valid-error-format
  [opts dispatch]
  (let [fmt (:format opts)
        allowed (if (contains? #{["pin"] ["snapshot" "capture"]} dispatch)
                  #{"human" "json" "yaml"}
                  #{"human" "json"})]
    (if (contains? allowed fmt) fmt "human")))

(defn- handle-dispatch-error
  [{:keys [cause dispatch wrong-input msg option opts tree prog inherit]}]
  (cond
    (or (= :input-exhausted cause)
        (and (= :no-match cause) (= "help" wrong-input)))
    (render-help {:tree tree :dispatch dispatch :prog prog :inherit inherit})

    (= :no-match cause)
    (let [err-msg (case dispatch
                    ["schema"] (str "Expected 'citena schema export' or 'citena schema bundle', got: "
                                    (pr-str wrong-input))
                    ["snapshot"] (str "Expected 'citena snapshot check', 'citena snapshot capture', 'citena snapshot fetch', or 'citena snapshot refresh', got: "
                                      (pr-str wrong-input))
                    (str "Unknown subcommand: " wrong-input))]
      (error-response "human" [(result/error :cli/unknown-subcommand err-msg)]))

    (and (= :validate cause) (= :format option))
    (error-response "human" [(result/error :cli/invalid-format
                                           (or msg (str "Invalid --format value: " (:format opts))))])

    (and (contains? #{:require :validate} cause)
         (contains? required-option-errors [dispatch option]))
    (let [[err-code err-msg] (get required-option-errors [dispatch option])
          fmt (valid-error-format opts dispatch)
          resp-fn (if (= ["snapshot" "check"] dispatch) snapshot-error-response error-response)]
      (resp-fn fmt [(result/error err-code err-msg)]))

    :else
    (error-response "human" [(result/error :cli/invalid-args
                                           (or msg (str "Invalid CLI option: " option)))])))

(defn run-cli
  "Pure-interface CLI dispatcher returning `{:exit int :out str :err str}`
  without calling `System/exit`."
  [args]
  (let [v-args (vec args)]
    (if (or (= ["--version"] v-args)
            (= ["-V"] v-args))
      {:exit exit-ok
       :out (str "citena " (citena-version) "\n")
       :err ""}
      (let [[dispatch-args synth-cmd-argv]
            (if (= "synth" (first v-args))
              (let [[flag-args cmd-argv] (split-cmd-argv (subvec v-args 1))]
                [(into ["synth"] flag-args) cmd-argv])
              [v-args nil])]
        (cli/dispatch (command-table synth-cmd-argv)
                      dispatch-args
                      {:prog "citena"
                       :restrict true
                       :help true
                       :help-fn render-help
                       :error-fn handle-dispatch-error})))))

(defn -main
  [& args]
  (let [{:keys [exit out err]} (run-cli args)]
    (when (seq out)
      (print out)
      (flush))
    (when (seq err)
      (binding [*out* *err*]
        (print err)
        (flush)))
    (shutdown-agents)
    (System/exit exit)))
