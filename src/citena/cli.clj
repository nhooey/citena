(ns citena.cli
  "Static AOT-safe offline CLI shell for `citena` built on `babashka/cli`.

  Zero `requiring-resolve` calls are used so GraalVM `native-image` closed-world
  analysis stays intact.

  Exit-code contract `(outcome, --strict) -> exit-code`:
  - `0`: fresh, `ambient_update`, or non-strict (`--no-strict` / `drift.strict: false`) `context_drift` / `:watch` gap / `inconclusive` ledger row.
  - `1`: `quote_drift`, stale/missing/corrupt `synth.lock.yaml`, broken graph/cycle, `changed` or expired observation ledger, or strict (default) `context_drift` / `:watch` gap / `inconclusive` ledger row.
  - `2`: CLI usage error, YAML/JSON schema validation failure, I/O error, or path/symlink containment violation."
  (:gen-class)
  (:require
   [babashka.cli :as cli]
   [babashka.fs :as bfs]
   [citena.api :as api]
   [citena.cli.common :as cli-common]
   [citena.cli.format :as cli-fmt]
   [citena.cli.pin :as cli-pin]
   [citena.cli.snapshot :as cli-snapshot]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.shell.fs :as fs]
   [citena.shell.synth-cmd :as synth-cmd]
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

(def exit-code-for-error
  "Maps a structured `citena.result` error map to CLI exit code `1` (graph,
  policy gate, or corrupt `synth.lock.yaml`) or `2` (usage, schema, I/O, or
  containment)."
  cli-common/exit-code-for-error)

(def exit-code-for-errors
  "Computes the CLI exit code for a non-empty vector of structured error maps."
  cli-common/exit-code-for-errors)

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

(defn- handle-verify
  [opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [{:keys [project raw-project source-store source-inventory]}
                   (cli-common/load-project-for-cli *working-dir* opts true)
                   :let [show-suppressed? (cli-common/resolve-cli-show-suppressed opts raw-project)]
                   v (cli-common/with-cli-parsers opts (:defaults raw-project)
                       (fn [workers]
                         (api/verify project
                                     (-> {:strict? (cli-common/resolve-cli-strict opts raw-project)
                                          :skip-drift? (boolean (:graph-only opts))
                                          :public-only? (boolean (:public-only opts))
                                          :show-suppressed? show-suppressed?
                                          :no-suppress? (boolean (:no-suppress opts))
                                          :source-store source-store
                                          :source-inventory source-inventory}
                                         (cli-common/assoc-cli-show-private opts)
                                         (medley/assoc-some
                                          :parsers workers
                                          :full-audit (when (:full-audit opts) true)
                                          :as-of (:as-of opts)
                                          :target-release (:target-release opts))))))]
     (result/ok {:v v :show-suppressed? show-suppressed?}))
   (fn [{:keys [v show-suppressed?]}]
     {:exit (:exit_code v)
      :out (cli-fmt/render-formatted fmt v #(cli-fmt/human-verify v show-suppressed?))
      :err ""})))

(defn- build-error-response
  [fmt errs]
  (if (some #(= :compose/missing-synth-output (:code %)) errs)
    (merge {:exit cli-common/exit-check-failed} (cli-fmt/format-error-output fmt errs))
    (cli-common/error-response fmt errs)))

(defn- handle-build
  [opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [{:keys [project raw-project source-store]}
                   (cli-common/load-project-for-cli *working-dir* opts false)
                   build-val (cli-common/with-cli-parsers opts (:defaults raw-project)
                               (fn [workers]
                                 (api/build project
                                            (-> {:source-store source-store
                                                 :require-synth? true}
                                                (cli-common/assoc-cli-show-private opts)
                                                (medley/assoc-some
                                                 :parsers workers
                                                 :strict? (when (contains? opts :strict) (boolean (:strict opts)))
                                                 :as-of (:as-of opts)
                                                 :target-release (:target-release opts))))))]
     (result/ok (:files build-val)))
   (fn [files]
     (cli-common/check-or-write-outputs opts fmt (:out opts) files
                                        {:check-ok "build --check: OK\n"
                                         :check-fail "build --check: OUT OF DATE\n"
                                         :write-human-fn cli-fmt/human-build-write}))
   build-error-response))

(defn- handle-drift
  [opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [{:keys [project raw-project source-store source-inventory]}
                   (cli-common/load-project-for-cli *working-dir* opts true)
                   :let [strict? (cli-common/resolve-cli-strict opts raw-project)
                         show-suppressed? (cli-common/resolve-cli-show-suppressed opts raw-project)]
                   report (cli-common/with-cli-parsers opts (:defaults raw-project)
                            (fn [workers]
                              (api/drift project
                                         (-> {:strict? strict?
                                              :show-suppressed? show-suppressed?
                                              :no-suppress? (boolean (:no-suppress opts))
                                              :source-store source-store
                                              :source-inventory source-inventory}
                                             (cli-common/assoc-cli-show-private opts)
                                             (medley/assoc-some
                                              :parsers workers
                                              :full-audit (when (:full-audit opts) true))))))]
     (result/ok {:report report :show-suppressed? show-suppressed?}))
   (fn [{:keys [report show-suppressed?]}]
     (let [failed? (or (pos? (get-in report [:summary :failed] 0))
                       (and (:strict report)
                            (pos? (get-in report [:summary :watch_gaps] 0))))]
       {:exit (if failed? cli-common/exit-check-failed cli-common/exit-ok)
        :out (cli-fmt/render-formatted fmt report #(cli-fmt/human-drift report show-suppressed?))
        :err ""}))))

(defn- handle-recover
  [opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [{:keys [project raw-project source-store]}
                   (cli-common/load-project-for-cli *working-dir* opts false)]
     (cli-common/with-cli-parsers opts (:defaults raw-project)
       (fn [workers]
         (api/recover project
                      (-> {:source-store source-store}
                          (cli-common/assoc-cli-show-private opts)
                          (medley/assoc-some :parsers workers))))))
   (fn [v]
     {:exit cli-common/exit-ok
      :out (cli-fmt/render-formatted fmt v #(cli-fmt/human-recover v))
      :err ""})))

(defn- handle-synth
  [cmd-argv opts fmt]
  (if (and (:check opts) (:write opts))
    (cli-common/error-response fmt [(result/error :cli/conflicting-flags
                                                  "Specify either --check or --write, not both")])
    (cli-common/result->cli-response
     fmt
     (result/let-ok [{:keys [project raw-project source-store]}
                     (cli-common/load-project-for-cli *working-dir* opts false)
                     :let [common-opts (cli-common/assoc-cli-show-private {:source-store source-store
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
                         lock-val (api/synth-lock project
                                                  (assoc common-opts
                                                         :synthesizer runner
                                                         :force? (boolean (:force opts))))
                         :let [lock-p (bfs/path (:lock-path raw-project))
                               parent-dir (or (some-> (bfs/parent lock-p) str) ".")
                               filename (bfs/file-name lock-p)]
                         _ (fs/write-outputs-atomically! parent-dir {filename (:lock-yaml lock-val)})]
           (result/ok {:mode :write :val lock-val}))
         (result/map-ok (api/synth-plan project common-opts)
                        #(hash-map :mode :plan :val %))))
     (fn [{:keys [mode val]}]
       (if (= :write mode)
         {:exit cli-common/exit-ok
          :out (cli-fmt/render-formatted fmt
                                         (select-keys val [:updated_ids :reused_ids :lock])
                                         #(cli-fmt/human-synth-write val))
          :err ""}
         {:exit (if (:up_to_date? val) cli-common/exit-ok cli-common/exit-check-failed)
          :out (cli-fmt/render-formatted fmt val #(cli-fmt/human-synth-plan val))
          :err ""})))))

(defn- handle-pairs
  [opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [{:keys [project raw-project]}
                   (cli-common/load-project-for-cli *working-dir* opts false)
                   res (api/pairs project (cli-common/assoc-cli-show-private {} opts))]
     (result/ok {:res res
                 :show-private? (cli-common/resolve-cli-show-private opts raw-project)}))
   (fn [{:keys [res show-private?]}]
     {:exit cli-common/exit-ok
      :out (cli-fmt/render-formatted fmt res #(cli-fmt/human-pairs res show-private?))
      :err ""})))

(defn- handle-provenance
  [opts fmt]
  (let [query-kw (keyword (:query opts))]
    (cli-common/result->cli-response
     fmt
     (result/let-ok [{:keys [project]}
                     (cli-common/load-project-for-cli *working-dir* opts false)]
       (api/provenance project
                       (-> {:query query-kw}
                           (cli-common/assoc-cli-show-private opts)
                           (medley/assoc-some :target (:target opts)))))
     (fn [v]
       {:exit cli-common/exit-ok
        :out (cli-fmt/format-provenance query-kw fmt v)
        :err ""}))))

(defn- handle-schema-export
  [opts _fmt]
  (let [schemas (:value (api/export-schemas))]
    (if-let [out-dir (:out opts)]
      (cli-common/result->cli-response
       "human"
       (fs/write-outputs-atomically! out-dir schemas)
       (fn [wr]
         {:exit cli-common/exit-ok
          :out (str "Exported " (count schemas) " schemas to " (:out-dir wr) "\n")
          :err ""}))
      {:exit cli-common/exit-ok
       :out (cli-fmt/format-json schemas)
       :err ""})))

(defn- handle-schema-bundle
  [opts fmt]
  (if (and (:check opts) (string/blank? (:out opts)))
    (cli-common/error-response fmt [(result/error :cli/missing-out
                                                  "schema bundle --check requires --out <bundled.json>")])
    (let [closure-mode (if (:open-allof opts)
                         :unevaluated-properties
                         :additional-properties)]
      (cli-common/result->cli-response
       fmt
       (result/let-ok [raw-schema (cli-common/read-yaml-or-json-file (:input opts))
                       {:keys [json]} (api/bundle-schema raw-schema {:closure-mode closure-mode})
                       target (if-let [out-path (:out opts)]
                                (cli-common/split-output-file-target out-path)
                                (result/ok nil))]
         (result/ok {:bundled-json json :target target}))
       (fn [{:keys [bundled-json target]}]
         (if target
           (cli-common/check-or-write-outputs
            opts fmt (:parent-dir target) {(:filename target) bundled-json}
            {:check-ok "schema bundle --check: OK\n"
             :check-fail "schema bundle --check: OUT OF DATE\n"
             :write-human-fn (fn [_] (str "Bundled schema to " (:out opts) "\n"))})
           {:exit cli-common/exit-ok
            :out bundled-json
            :err ""}))))))

(defn- wrap-command
  ([handler-fn]
   (wrap-command handler-fn cli-common/error-response))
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
      :fn (wrap-command handler-fn (or err-resp-fn cli-common/error-response))}
     :args->opts args->opts
     :epilog epilog)))

(defn- command-table
  [synth-cmd-argv]
  [(command-entry
    ["verify"]
    "Verify graph, drift, watch gaps, synth.lock.yaml, and ledgers offline"
    (merge cli-common/common-spec
           cli-common/ledger-eval-spec
           cli-common/drift-audit-spec
           {:strict {:coerce :boolean :desc "Escalate context_drift, watch gaps, unused witnesses, and inconclusive rows to exit 1 (default true; pass --no-strict to disable)"}
            :graph-only {:coerce :boolean :desc "Validate schemas, graph, watch gaps, and ledgers without citation drift"}
            :public-only {:coerce :boolean :desc "Reject local_file and non-public witnesses"}})
    handle-verify)
   (command-entry
    ["build"]
    "Compose and atomically emit output artifacts (or --check)"
    (merge cli-common/common-spec
           cli-common/ledger-eval-spec
           {:out {:ref "<dir>" :default "out" :desc "Output directory"}
            :strict {:coerce :boolean :desc "Escalate warnings during verification"}
            :check {:coerce :boolean :desc "Fail with exit 1 when output directory differs without writing"}})
    handle-build)
   (command-entry
    ["drift"]
    "Inspect 4-state citation drift and watch gaps"
    (merge cli-common/common-spec cli-common/drift-audit-spec)
    handle-drift)
   (command-entry
    ["recover"]
    "Propose non-mutating heuristic re-anchors"
    cli-common/common-spec
    handle-recover)
   (command-entry
    ["pin"]
    "Inspect minimal kernels and emit verified YAML 1.2 or JSON citation snippets"
    cli-pin/pin-spec
    (partial cli-pin/handle-pin #(cli-snapshot/run-capture-for-cli *working-dir* %))
    :err-resp-fn cli-pin/pin-error-response)
   (command-entry
    ["route"]
    "Resolve a URL to a canonical provider and target template offline"
    (merge cli-common/project-config-spec
           cli-common/user-config-spec
           cli-common/privacy-spec
           {:url {:ref "<url>" :coerce :string :desc "URL to route offline"}
            :format cli-common/default-format-opt})
    #(cli-snapshot/handle-route *working-dir* %1 %2)
    :args->opts [:url])
   {:cmds ["snapshot"]
    :doc "Evaluate offline candidate snapshots or run explicit out-of-band capture, fetch, and refresh"}
   (command-entry
    ["snapshot" "check"]
    "Evaluate an offline candidate snapshot against scoped source kernels"
    (merge cli-common/project-base-spec
           {:source-id (cli-common/non-blank-required-spec
                        "<ID>"
                        "Target source_id from sources.yaml"
                        "snapshot check requires --source-id <ID>")
            :path {:ref "<rel>" :coerce :string :desc "Relative source path (optional when inherited from SourceEntry)"}
            :candidate (cli-common/non-blank-required-spec
                        "<file>"
                        "Offline candidate UTF-8 snapshot file to evaluate"
                        "snapshot check requires --candidate <file>")
            :kernel-only {:coerce :boolean :desc "Gate updates strictly on Level 2/3 kernel changes (ignore outer_churn_only)"}})
    #(cli-snapshot/handle-snapshot-check *working-dir* %1 %2)
    :err-resp-fn cli-snapshot/snapshot-error-response)
   (command-entry
    ["snapshot" "capture"]
    "Out-of-band route and fetch a URL via an allowlisted capture plugin"
    (merge cli-common/project-config-spec
           cli-common/user-config-spec
           cli-common/capture-plugin-spec
           cli-common/privacy-spec
           {:url {:ref "<url>" :coerce :string :desc "URL to route and capture"}
            :out (cli-common/non-blank-required-spec
                  "<dir>"
                  "Target directory for vendored canonical snapshot"
                  "snapshot capture requires --out <dir>")
            :source-id {:ref "<id>" :coerce :string :desc "Optional source ID for capture metadata"}
            :format cli-common/yaml-format-opt})
    #(cli-snapshot/handle-snapshot-capture *working-dir* %1 %2)
    :args->opts [:url])
   (command-entry
    ["snapshot" "fetch"]
    "Acquire a declared source snapshot via an allowlisted capture plugin into citena/snapshots/"
    (merge cli-common/project-base-spec
           cli-common/user-config-spec
           cli-common/capture-plugin-spec
           {:source-id (cli-common/non-blank-required-spec
                        "<ID>"
                        "Target source_id declared in sources.yaml"
                        "snapshot fetch requires --source-id <ID>")})
    #(cli-snapshot/handle-snapshot-fetch *working-dir* %1 %2)
    :err-resp-fn cli-snapshot/snapshot-error-response)
   (command-entry
    ["snapshot" "refresh"]
    "Re-fetch and volatility-gate one or all snapshot-backed sources into citena/snapshots/"
    (merge cli-common/project-base-spec
           cli-common/user-config-spec
           cli-common/capture-plugin-spec
           {:source-id {:ref "<ID>" :coerce :string :desc "Optional single source_id to refresh (default: all snapshot-backed sources)"}
            :force {:coerce :boolean :desc "Write snapshots even when verdict is identical or outer_churn_only"}
            :kernel-only {:coerce :boolean :desc "Gate updates strictly on Level 2/3 kernel changes"}})
    #(cli-snapshot/handle-snapshot-refresh *working-dir* %1 %2)
    :err-resp-fn cli-snapshot/snapshot-error-response)
   (command-entry
    ["synth"]
    "Plan/check synthesis lock or run explicit --cmd argv synthesizer"
    (merge cli-common/common-spec
           {:check {:coerce :boolean :desc "Check synthesis lock freshness (default)"}
            :write {:coerce :boolean :desc "Run external synthesizer and update synth.lock.yaml"}
            :node {:ref "<ID>" :coerce [] :desc "Restrict synthesis to specified node IDs (repeatable)"}
            :force {:coerce :boolean :desc "Re-run even fresh synthesis nodes"}})
    (partial handle-synth synth-cmd-argv)
    :epilog "Trailing options: [--cmd ARGV...] (or --cmd=PROG ARGV...)")
   (command-entry
    ["pairs"]
    "Emit claim-versus-pinned-source review pairs"
    cli-common/common-spec
    handle-pairs)
   (command-entry
    ["provenance"]
    "Query provenance report, clusters, frontier, or blast-radius"
    (merge cli-common/common-spec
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
    {:input (cli-common/non-blank-required-spec
             "<file>"
             "Consumer Draft 2020-12 JSON or YAML schema template"
             "schema bundle requires --input <consumer-schema.json>")
     :out {:ref "<file>" :desc "Write bundled Draft 2020-12 JSON Schema to file (default stdout)"}
     :check {:coerce :boolean :desc "Exit 1 if --out differs from bundled output without writing"}
     :open-allof {:coerce :boolean :desc "Allow allOf extension of citena objects with unevaluatedProperties: false"}
     :format cli-common/default-format-opt}
    handle-schema-bundle)])

(defn- render-help
  [{:keys [tree dispatch prog inherit]}]
  {:exit cli-common/exit-ok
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
  [opts _dispatch]
  (let [fmt (:format opts)]
    (if (contains? #{"human" "json" "yaml"} fmt) fmt "human")))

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
      (cli-common/error-response "human" [(result/error :cli/unknown-subcommand err-msg)]))

    (and (= :validate cause) (= :format option))
    (cli-common/error-response "human" [(result/error :cli/invalid-format
                                                      (or msg (str "Invalid --format value: " (:format opts))))])

    (and (contains? #{:require :validate} cause)
         (contains? required-option-errors [dispatch option]))
    (let [[err-code err-msg] (get required-option-errors [dispatch option])
          fmt (valid-error-format opts dispatch)
          resp-fn (if (= ["snapshot" "check"] dispatch)
                    cli-snapshot/snapshot-error-response
                    cli-common/error-response)]
      (resp-fn fmt [(result/error err-code err-msg)]))

    :else
    (cli-common/error-response "human" [(result/error :cli/invalid-args
                                                      (or msg (str "Invalid CLI option: " option)))])))

(defn run-cli
  "Pure-interface CLI dispatcher returning `{:exit int :out str :err str}`
  without calling `System/exit`."
  [args]
  (let [v-args (vec args)]
    (if (or (= ["--version"] v-args)
            (= ["-V"] v-args))
      {:exit cli-common/exit-ok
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
