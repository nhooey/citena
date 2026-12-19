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
  "Maps a structured `citena.result` error map to CLI exit code `1` (graph or
  corrupt `synth.lock.json`) or `2` (usage, schema, I/O, or containment)."
  [err]
  (let [code (:code err)
        ns-part (when (keyword? code) (namespace code))]
    (cond
      (= "graph" ns-part) exit-check-failed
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

(defn- format-error-output
  [fmt errors]
  (if (= "json" fmt)
    {:out (format-json {:ok false :errors errors})
     :err ""}
    {:out ""
     :err (str (string/join "\n"
                            (map (fn [{:keys [code message path]}]
                                   (str "error [" (when code (name code)) "]"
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
                    :strict {:coerce :boolean :desc "Escalate context-drift, watch gaps, and inconclusive rows to exit 1"}})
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
                    :help {:coerce :boolean :alias :h :desc "Show help"}}})

(defn- usage-text
  []
  (str "Usage: citena <subcommand> [options]\n\n"
       "Subcommands:\n"
       "  verify        Verify graph, drift, watch gaps, synth.lock.json, and ledgers offline\n"
       "  build         Compose and atomically emit output artifacts (or --check)\n"
       "  drift         Inspect 4-state citation drift and watch gaps\n"
       "  recover       Propose non-mutating heuristic re-anchors\n"
       "  synth         Plan/check synthesis lock or run explicit --cmd argv synthesizer\n"
       "  pairs         Emit claim-versus-pinned-source review pairs\n"
       "  provenance    Query provenance report, clusters, frontier, or blast-radius\n"
       "  schema export Export authoritative offline Draft 2020-12 JSON Schemas\n"))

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

(defn- load-project-and-sources
  [opts need-inventory?]
  (let [file-opts {:sources (:sources opts)
                   :citations (:citations opts)
                   :document (:document opts)
                   :ledgers (:ledger opts)
                   :lock (:lock opts)
                   :watch (:watch opts)}
        proj-res (fs/read-project-dir (or (:project opts) ".") file-opts)]
    (if (result/err? proj-res)
      proj-res
      (let [raw-project (:value proj-res)
            include-inventory? (and need-inventory? (boolean (seq (:watch raw-project))))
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
        s-sum (get-in v [:synth :summary])]
    (str (if (:passed? v) "verify: OK" "verify: FAILED")
         " (strict=" (boolean (:strict? v)) ")\n"
         "drift: total=" (:total d-sum 0)
         " fresh=" (:fresh d-sum 0)
         " ambient-update=" (:ambient-update d-sum 0)
         " context-drift=" (:context-drift d-sum 0)
         " quote-drift=" (:quote-drift d-sum 0)
         " watch-gaps=" (:watch_gaps d-sum 0) "\n"
         "synth: total=" (:total s-sum 0)
         " fresh=" (:fresh s-sum 0) "\n"
         "ledgers: " (count (:ledgers v))
         (when (seq (:failures v))
           (str "\nfailures: " (string/join ", " (map name (:failures v)))))
         "\n")))

(defn- human-drift
  [report]
  (let [s (:summary report)]
    (str "drift: total=" (:total s 0)
         " fresh=" (:fresh s 0)
         " ambient-update=" (:ambient-update s 0)
         " context-drift=" (:context-drift s 0)
         " quote-drift=" (:quote-drift s 0)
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
          {:exit exit-ok :out (usage-text) :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts true)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store source-inventory]} (:value loaded-res)
                       res (api/verify raw-project
                                       (cond-> {:strict? (boolean (:strict opts))
                                                :show-private (boolean (:show-private opts))
                                                :source-store source-store
                                                :source-inventory source-inventory}
                                         (some? (:as-of opts)) (assoc :as-of (:as-of opts))
                                         (some? (:target-release opts)) (assoc :target-release (:target-release opts))))]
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
          {:exit exit-ok :out (usage-text) :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store]} (:value loaded-res)
                       build-res (api/build raw-project
                                            (cond-> {:show-private (boolean (:show-private opts))
                                                     :source-store source-store
                                                     :require-synth? true}
                                              (some? (:as-of opts)) (assoc :as-of (:as-of opts))
                                              (some? (:target-release opts)) (assoc :target-release (:target-release opts))))]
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
          {:exit exit-ok :out (usage-text) :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts true)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store source-inventory]} (:value loaded-res)
                       strict? (boolean (:strict opts))
                       res (api/drift raw-project
                                      {:strict? strict?
                                       :show-private (boolean (:show-private opts))
                                       :source-store source-store
                                       :source-inventory source-inventory})]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [report (:value res)
                           failed? (or (pos? (get-in report [:summary :failed] 0))
                                       (and strict? (pos? (get-in report [:summary :watch_gaps] 0))))]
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
          {:exit exit-ok :out (usage-text) :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [{:keys [raw-project source-store]} (:value loaded-res)
                       res (api/recover raw-project
                                        {:show-private (boolean (:show-private opts))
                                         :source-store source-store})]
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
          {:exit exit-ok :out (usage-text) :err ""}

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
                       common-opts {:show-private (boolean (:show-private opts))
                                    :source-store source-store
                                    :node-ids (:node opts)}]
                   (if (:write opts)
                     (let [argv (or cmd-argv (synth-cmd/load-user-synth-cmd))
                           argv-res (synth-cmd/validate-argv argv)]
                       (if (result/err? argv-res)
                         (error-response fmt (:errors argv-res))
                         (let [runner (synth-cmd/make-runner (:value argv-res))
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
          {:exit exit-ok :out (usage-text) :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [res (api/pairs (:raw-project (:value loaded-res))
                                      {:show-private (boolean (:show-private opts))})]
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
          {:exit exit-ok :out (usage-text) :err ""}
          (run-handler-with-fmt
           fmt
           (fn []
             (let [loaded-res (load-project-and-sources opts false)]
               (if (result/err? loaded-res)
                 (error-response fmt (:errors loaded-res))
                 (let [query-kw (keyword (:query opts))
                       res (api/provenance (:raw-project (:value loaded-res))
                                           (cond-> {:query query-kw
                                                    :show-private (boolean (:show-private opts))}
                                             (some? (:target opts)) (assoc :target (:target opts))))]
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

(defn- handle-schema
  [raw-args]
  (let [[sub & rest-args] raw-args]
    (cond
      (or (= "-h" sub) (= "--help" sub))
      {:exit exit-ok :out (usage-text) :err ""}

      (not= "export" sub)
      (error-response "human" [(result/error :cli/unknown-subcommand
                                             (str "Expected 'citena schema export', got: " (pr-str sub)))])

      :else
      (let [opts-res (parse-subcommand-opts (get subcommand-specs "schema-export") rest-args)]
        (if (result/err? opts-res)
          (error-response "human" (:errors opts-res))
          (let [opts (:value opts-res)]
            (if (:help opts)
              {:exit exit-ok :out (usage-text) :err ""}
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
                   :err ""})))))))))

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
