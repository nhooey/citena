(ns citena.cli
  "Static AOT-safe offline CLI shell for `citena` built on `babashka/cli`.

  Zero `requiring-resolve` calls are used so GraalVM `native-image` closed-world
  analysis stays intact.

  Exit-code contract `(outcome, --strict) -> exit-code`:
  - `0`: fresh, `ambient-update`, or non-strict `context-drift` / `:watch` gap / `inconclusive` ledger row.
  - `1`: `quote-drift`, stale/missing/corrupt `synth.lock.json`, broken graph/cycle, `changed` or expired observation ledger, or `--strict`-escalated `context-drift` / `:watch` gap / `inconclusive` ledger row.
  - `2`: CLI usage error, YAML/JSON schema validation failure, I/O error, or path/symlink containment violation."
  (:gen-class)
  (:require
   [babashka.cli :as cli]
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
   [clojure.string :as string]))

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

(defn- format-json
  [data]
  (str (hash/canonical-json data) "\n"))

(defn- format-error-code
  [code]
  (cond
    (keyword? code) (if-let [ns-part (namespace code)]
                      (str ns-part "/" (name code))
                      (name code))
    (some? code) (str code)
    :else ""))

(defn- format-error-output
  [fmt errors]
  (if (= "json" fmt)
    {:out (format-json {:ok false :errors errors})
     :err ""}
    {:out ""
     :err (str (string/join "\n"
                            (map (fn [{:keys [code message path]}]
                                   (str "error [" (format-error-code code) "]"
                                        (when (seq path) (str " " (string/join "." (map str path))))
                                        ": " message))
                                 errors))
               "\n")}))

(defn- error-response
  [fmt errors]
  (merge {:exit (exit-code-for-errors errors)}
         (format-error-output fmt errors)))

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

(def ^:private common-spec
  {:project {:ref "<dir>" :desc "Project directory (default .)"}
   :config {:ref "<file>" :desc "Override citena.yaml configuration path"}
   :source {:ref "<ID=PATH>" :coerce [] :desc "Read-only source directory mapping (repeatable)"}
   :document {:ref "<file>" :desc "Override Hybrid B or IR document path"}
   :sources {:ref "<file>" :desc "Override sources.yaml path"}
   :citations {:ref "<file>" :desc "Override citations.yaml path"}
   :ledger {:ref "<file>" :coerce [] :desc "Observation ledger path (repeatable)"}
   :lock {:ref "<file>" :desc "Override synth.lock.json path"}
   :watch {:ref "<file>" :desc "Override watch.yaml path"}
   :allow-store-root {:ref "<path>" :coerce [] :desc "Declared read-only /nix/store symlink root (repeatable)"}
   :show-private {:coerce :boolean :desc "Disable private witness redaction"}
   :format {:ref "<human|json>" :default "human" :desc "Output format"}
   :help {:coerce :boolean :alias :h :desc "Show help"}})

(def ^:private subcommand-specs
  {"verify" (merge common-spec
                   {:as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger expiration checks"}
                    :target-release {:ref "<ver>" :desc "Target release version for release_range checks"}
                    :strict {:coerce :boolean :desc "Escalate context-drift, watch gaps, unused witnesses, and inconclusive rows to exit 1"}
                    :no-drift {:coerce :boolean :desc "Skip citation drift evaluation against source checkouts (alias for --graph-only)"}
                    :graph-only {:coerce :boolean :desc "Validate schemas, graph, watch gaps, and ledgers without citation drift"}
                    :public-only {:coerce :boolean :desc "Reject local_file and non-public witnesses"}})
   "build" (merge (dissoc common-spec :format)
                  {:out {:ref "<dir>" :default "out" :desc "Output directory"}
                   :as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger expiration checks"}
                   :target-release {:ref "<ver>" :desc "Target release version for release_range checks"}
                   :strict {:coerce :boolean :desc "Escalate warnings during verification"}
                   :check {:coerce :boolean :desc "Fail with exit 1 when output directory differs without writing"}
                   :format {:ref "<human|json>" :default "human" :desc "Output format"}})
   "drift" (merge common-spec
                  {:strict {:coerce :boolean :desc "Escalate context-drift and watch gaps to exit 1"}})
   "recover" common-spec
   "synth" (merge common-spec
                  {:check {:coerce :boolean :desc "Check synthesis lock freshness (default)"}
                   :write {:coerce :boolean :desc "Run external synthesizer and update synth.lock.json"}
                   :node {:ref "<ID>" :coerce [] :desc "Restrict synthesis to specified node IDs (repeatable)"}
                   :force {:coerce :boolean :desc "Re-run even fresh synthesis nodes"}})
   "pairs" common-spec
   "provenance" (merge common-spec
                       {:query {:ref "<report|clusters|frontier|blast-radius>"
                                :default "report"
                                :desc "Provenance query kind"}
                        :target {:ref "<ID>" :desc "Target ID or path for blast-radius"}})
   "schema-export" {:out {:ref "<dir>" :desc "Write exported schemas to directory"}
                    :help {:coerce :boolean :alias :h :desc "Show help"}}
   "schema-bundle" {:input {:ref "<file>" :desc "Consumer Draft 2020-12 JSON or YAML schema template"}
                    :out {:ref "<file>" :desc "Write bundled Draft 2020-12 JSON Schema to file (default stdout)"}
                    :check {:coerce :boolean :desc "Exit 1 if --out differs from bundled output without writing"}
                    :open-allof {:coerce :boolean :desc "Allow allOf extension of citena objects with unevaluatedProperties: false"}
                    :format {:ref "<human|json>" :default "human" :desc "Output format for status and errors"}
                    :help {:coerce :boolean :alias :h :desc "Show help"}}})

(def ^:private subcommand-summaries
  {"verify" "Verify graph, drift, watch gaps, synth.lock.json, and ledgers offline"
   "build" "Compose and atomically emit output artifacts (or --check)"
   "drift" "Inspect 4-state citation drift and watch gaps"
   "recover" "Propose non-mutating heuristic re-anchors"
   "synth" "Plan/check synthesis lock or run explicit --cmd argv synthesizer"
   "pairs" "Emit claim-versus-pinned-source review pairs"
   "provenance" "Query provenance report, clusters, frontier, or blast-radius"
   "schema-export" "Export authoritative offline Draft 2020-12 JSON Schemas"
   "schema-bundle" "Bundle offline urn:citena:schema: references into a self-contained JSON Schema"})

(def ^:private subcommand-order
  [["verify" "verify"]
   ["build" "build"]
   ["drift" "drift"]
   ["recover" "recover"]
   ["synth" "synth"]
   ["pairs" "pairs"]
   ["provenance" "provenance"]
   ["schema-export" "schema export"]
   ["schema-bundle" "schema bundle"]])

(defn- usage-text
  []
  (let [width (apply max (map (comp count second) subcommand-order))
        rows (map (fn [[k label]]
                    (format (str "  %-" width "s %s\n")
                            label
                            (get subcommand-summaries k)))
                  subcommand-order)]
    (str "Usage: citena <subcommand> [options]\n\n"
         "Subcommands:\n"
         (apply str rows)
         "\n"
         "Run 'citena <subcommand> --help' for subcommand options.\n")))

(defn- subcommand-usage-text
  [cmd-key]
  (let [spec (get subcommand-specs cmd-key)
        display-cmd (case cmd-key
                      "schema-export" "schema export"
                      "schema-bundle" "schema bundle"
                      cmd-key)
        usage-suffix (if (= "synth" cmd-key) " [options] [--cmd ARGV...]" " [options]")
        summary (get subcommand-summaries cmd-key)
        opt-order (let [non-help (sort-by name (remove #{:help} (keys spec)))]
                    (cond-> (vec non-help)
                      (contains? spec :help) (conj :help)))]
    (str "Usage: citena " display-cmd usage-suffix "\n\n"
         (when summary (str summary "\n\n"))
         "Options:\n"
         (cli/format-opts {:spec spec :order opt-order})
         "\n")))

(defn- schema-usage-text
  []
  (str "Usage: citena schema <export|bundle> [options]\n\n"
       "Subcommands:\n"
       "  export  " (get subcommand-summaries "schema-export") "\n"
       "  bundle  " (get subcommand-summaries "schema-bundle") "\n\n"
       "Run 'citena schema <export|bundle> --help' for options.\n"))

(defn- parse-subcommand-opts
  [spec raw-args]
  (let [parse-err (volatile! nil)
        parsed (try
                 (cli/parse-opts raw-args
                                 {:spec spec
                                  :restrict true
                                  :error-fn (fn [err]
                                              (vreset! parse-err err))})
                 (catch Exception ex
                   (vreset! parse-err {:msg (.getMessage ex)})
                   nil))]
    (if-let [err @parse-err]
      (result/err :cli/invalid-args
                  (or (:msg err) (str "Invalid CLI option: " (:option err))))
      (if (and (contains? spec :format)
               (not (#{"human" "json"} (:format parsed))))
        (result/err :cli/invalid-format
                    (str "Invalid --format value (expected human or json): " (:format parsed)))
        (result/ok parsed)))))

(defn- run-handler-with-fmt
  [fmt f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo ex
      (if-let [err (:citena/containment-error (ex-data ex))]
        (error-response fmt [err])
        (error-response fmt [(result/error :cli/error (.getMessage ex))])))))

(defn- resolve-cli-strict
  [opts raw-project]
  (cond
    (contains? opts :strict) (boolean (:strict opts))
    (some? (get-in raw-project [:defaults :drift :strict]))
    (boolean (get-in raw-project [:defaults :drift :strict]))
    (some? (get-in raw-project [:defaults "drift" "strict"]))
    (boolean (get-in raw-project [:defaults "drift" "strict"]))
    :else false))

(defn- assoc-cli-show-private
  [api-opts cli-opts]
  (if (contains? cli-opts :show-private)
    (assoc api-opts :show-private (boolean (:show-private cli-opts)))
    api-opts))

(defn- load-project-and-sources
  [opts need-inventory?]
  (let [file-opts {:config (:config opts)
                   :sources (:sources opts)
                   :citations (:citations opts)
                   :document (:document opts)
                   :ledgers (:ledger opts)
                   :lock (:lock opts)
                   :watch (:watch opts)}
        proj-res (fs/read-project-dir (or (:project opts) ".") file-opts)]
    (if (result/err? proj-res)
      proj-res
      (let [raw-project (:value proj-res)
            include-inventory? (and need-inventory?
                                    (or (some? (:watch-yaml raw-project))
                                        (boolean (seq (:watch raw-project)))))
            src-res (if (seq (:source opts))
                      (sources/open-source-store (:source opts)
                                                 {:allowed-store-roots (:allow-store-root opts)
                                                  :include-inventory? include-inventory?})
                      (result/ok {:source-store nil :inventory {}}))]
        (if (result/err? src-res)
          src-res
          (result/ok {:raw-project raw-project
                      :source-store (:source-store (:value src-res))
                      :source-inventory (:inventory (:value src-res))}))))))

(defn- human-verify
  [v]
  (let [d-sum (get-in v [:drift :summary])
        s-sum (get-in v [:synth :summary])
        unused (:unused_witnesses v)]
    (str (if (:passed? v) "verify: OK" "verify: FAILED")
         " (strict=" (boolean (:strict? v)) ")\n"
         (if (:drift_skipped? v)
           (str "drift: skipped watch-gaps=" (:watch_gaps d-sum 0) "\n")
           (str "drift: total=" (:total d-sum 0)
                " fresh=" (:fresh d-sum 0)
                " ambient-update=" (:ambient-update d-sum 0)
                " context-drift=" (:context-drift d-sum 0)
                " quote-drift=" (:quote-drift d-sum 0)
                " unanchored=" (:unanchored d-sum 0)
                " watch-gaps=" (:watch_gaps d-sum 0) "\n"))
         "synth: total=" (:total s-sum 0)
         " fresh=" (:fresh s-sum 0) "\n"
         "ledgers: " (count (:ledgers v))
         (when (seq unused)
           (str "\nwarnings: " (count unused) " unused witness(es): "
                (string/join ", " (map :source_id unused))))
         (when (seq (:failures v))
           (str "\nfailures: " (string/join ", " (map format-error-code (:failures v)))))
         "\n")))

(defn- human-drift
  [report]
  (let [s (:summary report)]
    (str "drift: total=" (:total s 0)
         " fresh=" (:fresh s 0)
         " ambient-update=" (:ambient-update s 0)
         " context-drift=" (:context-drift s 0)
         " quote-drift=" (:quote-drift s 0)
         " unanchored=" (:unanchored s 0)
         " failed=" (:failed s 0)
         " watch-gaps=" (:watch_gaps s 0) "\n"
         (string/join
          ""
          (for [item (:results report)]
            (str "  - " (:source_id item)
                 (when-let [cid (:citation_id item)] (str " (" cid ")"))
                 ": " (name (:status item))
                 " [" (name (:reason item)) "]"
                 (when (:rejected_alert item) " [REJECTED-ALERT]")
                 "\n"))))))

(defn- human-recover
  [val]
  (let [props (:proposals val)]
    (if (empty? props)
      "recover: no drifted citations requiring recovery\n"
      (str "recover: " (count props) " proposal(s) (mutated=false)\n"
           (string/join
            ""
            (for [p props]
              (str "  - " (:source_id p)
                   (when-let [cid (:citation_id p)] (str " (" cid ")"))
                   ": " (count (:candidates p)) " candidate(s)\n")))))))

(defn- human-synth-plan
  [plan]
  (if (:up_to_date? plan)
    "synth: up to date\n"
    (str "synth: " (count (:items plan)) " stale/missing/corrupt node(s)\n"
         (string/join "" (for [it (:items plan)]
                           (str "  - " (:node_id it) ": " (name (:status it)) "\n"))))))

(defn- handle-verify
  [raw-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "verify") raw-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (if (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "verify") :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts true)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store source-inventory]} (:value loaded-res)
                       res (api/verify raw-project
                                       (-> {:strict? (resolve-cli-strict opts raw-project)
                                            :skip-drift? (boolean (or (:no-drift opts) (:graph-only opts)))
                                            :public-only? (boolean (:public-only opts))
                                            :source-store source-store
                                            :source-inventory source-inventory}
                                           (assoc-cli-show-private opts)
                                           (cond-> (some? (:as-of opts)) (assoc :as-of (:as-of opts))
                                                   (some? (:target-release opts)) (assoc :target-release (:target-release opts)))))]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [v (:value res)]
                       {:exit (:exit_code v)
                        :out (if (= "json" fmt) (format-json v) (human-verify v))
                        :err ""}))))))))))))

(defn- handle-build
  [raw-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "build") raw-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (if (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "build") :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store]} (:value loaded-res)
                       build-res (api/build raw-project
                                            (-> {:source-store source-store
                                                 :require-synth? true}
                                                (assoc-cli-show-private opts)
                                                (cond-> (contains? opts :strict) (assoc :strict? (boolean (:strict opts)))
                                                        (some? (:as-of opts)) (assoc :as-of (:as-of opts))
                                                        (some? (:target-release opts)) (assoc :target-release (:target-release opts)))))]
                   (if (result/err? build-res)
                     (let [errs (:errors build-res)
                           missing-synth? (some #(= :compose/missing-synth-output (:code %)) errs)]
                       (if missing-synth?
                         (merge {:exit exit-check-failed} (format-error-output fmt errs))
                         (error-response fmt errs)))
                     (let [files (:files (:value build-res))
                           out-dir (:out opts)]
                       (if (:check opts)
                         (let [chk-res (fs/check-outputs out-dir files)]
                           (if (result/err? chk-res)
                             (error-response fmt (:errors chk-res))
                             (let [chk (:value chk-res)]
                               {:exit (if (:up-to-date? chk) exit-ok exit-check-failed)
                                :out (if (= "json" fmt)
                                       (format-json chk)
                                       (str (if (:up-to-date? chk) "build --check: OK\n" "build --check: OUT OF DATE\n")))
                                :err ""})))
                         (let [write-res (fs/write-outputs-atomically! out-dir files)]
                           (if (result/err? write-res)
                             (error-response fmt (:errors write-res))
                             (let [wr (:value write-res)]
                               {:exit exit-ok
                                :out (if (= "json" fmt)
                                       (format-json wr)
                                       (str "build: wrote " (count (:written wr))
                                            ", unchanged " (count (:unchanged wr))
                                            " under " (:out-dir wr) "\n"))
                                :err ""}))))))))))))))))

(defn- handle-drift
  [raw-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "drift") raw-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (if (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "drift") :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts true)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store source-inventory]} (:value loaded-res)
                       strict? (resolve-cli-strict opts raw-project)
                       res (api/drift raw-project
                                      (-> {:strict? strict?
                                           :source-store source-store
                                           :source-inventory source-inventory}
                                          (assoc-cli-show-private opts)))]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [report (:value res)
                           failed? (or (pos? (get-in report [:summary :failed] 0))
                                       (and (:strict report)
                                            (pos? (get-in report [:summary :watch_gaps] 0))))]
                       {:exit (if failed? exit-check-failed exit-ok)
                        :out (if (= "json" fmt) (format-json report) (human-drift report))
                        :err ""}))))))))))))

(defn- handle-recover
  [raw-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "recover") raw-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (if (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "recover") :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store]} (:value loaded-res)
                       res (api/recover raw-project
                                        (-> {:source-store source-store}
                                            (assoc-cli-show-private opts)))]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [v (:value res)]
                       {:exit exit-ok
                        :out (if (= "json" fmt) (format-json v) (human-recover v))
                        :err ""}))))))))))))

(defn- handle-synth
  [raw-args]
  (let [[flag-args cmd-argv] (split-cmd-argv raw-args)
        opts-res (parse-subcommand-opts (get subcommand-specs "synth") flag-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (cond
          (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "synth") :err ""}

          (and (:check opts) (:write opts))
          (error-response fmt [(result/error :cli/conflicting-flags
                                             "Specify either --check or --write, not both")])

          :else
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store]} (:value loaded-res)
                       common-opts (-> {:source-store source-store
                                        :node-ids (:node opts)}
                                       (assoc-cli-show-private opts))]
                   (if (:write opts)
                     (let [argv (or cmd-argv (synth-cmd/load-user-synth-cmd))
                           argv-res (synth-cmd/validate-argv argv)]
                       (if (result/err? argv-res)
                         (error-response fmt (:errors argv-res))
                         (let [cfg-res (defaults/resolve-config (:defaults raw-project))
                               synth-cfg (when (result/ok? cfg-res) (:synthesis (:value cfg-res)))
                               runner (synth-cmd/make-runner
                                       (:value argv-res)
                                       (cond-> {}
                                         (:timeout_seconds synth-cfg)
                                         (assoc :timeout-seconds (:timeout_seconds synth-cfg))
                                         (:max_stdout_bytes synth-cfg)
                                         (assoc :max-stdout-bytes (:max_stdout_bytes synth-cfg))))
                               lock-res (api/synth-lock raw-project
                                                        (assoc common-opts
                                                               :synthesizer runner
                                                               :force? (boolean (:force opts))))]
                           (if (result/err? lock-res)
                             (error-response fmt (:errors lock-res))
                             (let [lock-path (:lock-path raw-project)
                                   parent-dir (or (let [p (.getParent (java.nio.file.Path/of ^String lock-path (into-array String [])))]
                                                    (when p (str p)))
                                                  ".")
                                   filename (str (.getFileName (java.nio.file.Path/of ^String lock-path (into-array String []))))
                                   write-res (fs/write-outputs-atomically!
                                              parent-dir
                                              {filename (:lock-json (:value lock-res))})]
                               (if (result/err? write-res)
                                 (error-response fmt (:errors write-res))
                                 {:exit exit-ok
                                  :out (if (= "json" fmt)
                                         (format-json (select-keys (:value lock-res)
                                                                   [:updated_ids :reused_ids :lock]))
                                         (str "synth: updated " (count (:updated_ids (:value lock-res)))
                                              ", reused " (count (:reused_ids (:value lock-res))) "\n"))
                                  :err ""}))))))
                     (let [plan-res (api/synth-plan raw-project common-opts)]
                       (if (result/err? plan-res)
                         (error-response fmt (:errors plan-res))
                         (let [plan (:value plan-res)]
                           {:exit (if (:up_to_date? plan) exit-ok exit-check-failed)
                            :out (if (= "json" fmt) (format-json plan) (human-synth-plan plan))
                            :err ""}))))))))))))))

(defn- handle-pairs
  [raw-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "pairs") raw-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (if (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "pairs") :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [res (api/pairs (:raw-project (:value loaded-res))
                                      (assoc-cli-show-private {} opts))]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [v (:value res)]
                       {:exit exit-ok
                        :out (if (= "json" fmt)
                               (format-json v)
                               (str "pairs: " (count (:pairs v)) " claim-source pair(s)\n"))
                        :err ""}))))))))))))

(defn- handle-provenance
  [raw-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "provenance") raw-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (if (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "provenance") :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [query-kw (keyword (:query opts))
                       res (api/provenance (:raw-project (:value loaded-res))
                                           (-> {:query query-kw}
                                               (assoc-cli-show-private opts)
                                               (cond-> (some? (:target opts)) (assoc :target (:target opts)))))]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [v (:value res)]
                       {:exit exit-ok
                        :out (if (= :report query-kw)
                               (:json v)
                               (if (= "json" fmt)
                                 (format-json v)
                                 (str (json/generate-string v {:pretty true}) "\n")))
                        :err ""}))))))))))))

(defn- split-output-file-target
  [out-path]
  (if (or (not (string? out-path)) (string/blank? out-path))
    (result/err :cli/invalid-out "Output file path must be a non-empty file path")
    (let [p (java.nio.file.Path/of ^String out-path (into-array String []))
          file-name (.getFileName p)]
      (cond
        (or (nil? file-name)
            (contains? #{"." ".."} (str file-name)))
        (result/err :cli/invalid-out
                    (str "Output path must name a file, not a directory: " out-path))

        (java.nio.file.Files/isDirectory p (into-array java.nio.file.LinkOption []))
        (result/err :cli/invalid-out
                    (str "Output path is an existing directory: " out-path))

        :else
        (result/ok {:parent-dir (or (when-let [parent (.getParent p)] (str parent)) ".")
                    :filename (str file-name)})))))

(defn- handle-schema-export
  [rest-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "schema-export") rest-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)]
        (if (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "schema-export") :err ""}
          (let [schemas (:value (api/export-schemas))]
            (if-let [out-dir (:out opts)]
              (let [write-res (fs/write-outputs-atomically! out-dir schemas)]
                (if (result/err? write-res)
                  (error-response "human" (:errors write-res))
                  {:exit exit-ok
                   :out (str "Exported " (count schemas) " schemas to " (:out-dir (:value write-res)) "\n")
                   :err ""}))
              {:exit exit-ok
               :out (format-json schemas)
               :err ""})))))))

(defn- handle-schema-bundle
  [rest-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "schema-bundle") rest-args)]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (cond
          (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "schema-bundle") :err ""}

          (string/blank? (:input opts))
          (error-response fmt [(result/error :cli/missing-input
                                             "schema bundle requires --input <consumer-schema.json>")])

          (and (:check opts) (string/blank? (:out opts)))
          (error-response fmt [(result/error :cli/missing-out
                                             "schema bundle --check requires --out <bundled.json>")])

          :else
          (run-handler-with-fmt
           fmt
           (fn []
             (let [input-path (:input opts)
                   lower-in (string/lower-case input-path)
                   read-res (if (or (string/ends-with? lower-in ".yaml")
                                    (string/ends-with? lower-in ".yml"))
                              (fs/read-yaml-file input-path)
                              (fs/read-json-file input-path))]
               (if (result/err? read-res)
                 (error-response fmt (:errors read-res))
                 (let [closure-mode (if (:open-allof opts)
                                      :unevaluated-properties
                                      :additional-properties)
                       bundle-res (api/bundle-schema (:value read-res)
                                                     {:closure-mode closure-mode})]
                   (if (result/err? bundle-res)
                     (error-response fmt (:errors bundle-res))
                     (let [bundled-json (:json (:value bundle-res))]
                       (if-let [out-path (:out opts)]
                         (let [target-res (split-output-file-target out-path)]
                           (if (result/err? target-res)
                             (error-response fmt (:errors target-res))
                             (let [{:keys [parent-dir filename]} (:value target-res)]
                               (if (:check opts)
                                 (let [chk-res (fs/check-outputs parent-dir {filename bundled-json})]
                                   (if (result/err? chk-res)
                                     (error-response fmt (:errors chk-res))
                                     (let [chk (:value chk-res)]
                                       {:exit (if (:up-to-date? chk) exit-ok exit-check-failed)
                                        :out (if (= "json" fmt)
                                               (format-json chk)
                                               (if (:up-to-date? chk)
                                                 "schema bundle --check: OK\n"
                                                 "schema bundle --check: OUT OF DATE\n"))
                                        :err ""})))
                                 (let [write-res (fs/write-outputs-atomically! parent-dir {filename bundled-json})]
                                   (if (result/err? write-res)
                                     (error-response fmt (:errors write-res))
                                     (let [wr (:value write-res)]
                                       {:exit exit-ok
                                        :out (if (= "json" fmt)
                                               (format-json wr)
                                               (str "Bundled schema to " out-path "\n"))
                                        :err ""})))))))
                         {:exit exit-ok
                          :out bundled-json
                          :err ""})))))))))))))

(defn- handle-schema
  [raw-args]
  (let [[sub & rest-args] raw-args]
    (case sub
      (nil "-h" "--help" "help")
      {:exit exit-ok :out (schema-usage-text) :err ""}

      "export" (handle-schema-export rest-args)
      "bundle" (handle-schema-bundle rest-args)

      (error-response "human" [(result/error :cli/unknown-subcommand
                                             (str "Expected 'citena schema export' or 'citena schema bundle', got: "
                                                  (pr-str sub)))]))))

(def ^:private dispatch-table
  {"verify" handle-verify
   "build" handle-build
   "drift" handle-drift
   "recover" handle-recover
   "synth" handle-synth
   "pairs" handle-pairs
   "provenance" handle-provenance
   "schema" handle-schema})

(defn run-cli
  "Pure-interface CLI dispatcher returning `{:exit int :out str :err str}`
  without calling `System/exit`."
  [args]
  (let [[cmd & rest-args] args]
    (cond
      (or (nil? cmd) (= "-h" cmd) (= "--help" cmd) (= "help" cmd))
      {:exit exit-ok :out (usage-text) :err ""}

      :else
      (if-let [handler (get dispatch-table cmd)]
        (try
          (handler rest-args)
          (catch clojure.lang.ExceptionInfo ex
            (if-let [err (:citena/containment-error (ex-data ex))]
              (error-response "human" [err])
              (error-response "human" [(result/error :cli/error (.getMessage ex))]))))
        (error-response "human" [(result/error :cli/unknown-subcommand
                                               (str "Unknown subcommand: " cmd))])))))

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
