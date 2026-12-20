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
   [citena.schema :as schema]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
   [citena.yaml :as yaml]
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

(defn- format-candidate-line
  [cand]
  (cond
    (contains? cand :start)
    (str "  occurrence " (:occurrence cand)
         " [" (:start cand) ".." (:end cand) "]:"
         " prefix=" (pr-str (:prefix cand))
         " quote=" (pr-str (:quote cand))
         " suffix=" (pr-str (:suffix cand)))

    (contains? cand :byte_start)
    (str "  occurrence " (:occurrence cand)
         " [bytes " (:byte_start cand) ".." (:byte_end cand) "]"
         (when (some? (:preview cand))
           (str ": " (pr-str (:preview cand)))))

    :else
    (str "  candidate " (pr-str cand))))

(defn- format-error-output
  [fmt errors]
  (if (= "json" fmt)
    {:out (format-json {:ok false :errors errors})
     :err ""}
    {:out ""
     :err (str (string/join "\n"
                            (map (fn [{:keys [code message path candidates]}]
                                   (str "error [" (format-error-code code) "]"
                                        (when (seq path) (str " " (string/join "." (map str path))))
                                        ": " message
                                        (when (seq candidates)
                                          (str "\n" (string/join "\n" (map format-candidate-line candidates))))))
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
                    :full-audit {:coerce :boolean :desc "Disable layered short-circuiting and recompute all Level 1-3 hashes"}
                    :show-suppressed {:coerce :boolean :desc "Display suppressed outer-churn items in human output"}
                    :no-suppress {:coerce :boolean :desc "Disable outer_churn: suppress globally and evaluate raw ambient-update"}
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
                  {:strict {:coerce :boolean :desc "Escalate context-drift and watch gaps to exit 1"}
                   :full-audit {:coerce :boolean :desc "Disable layered short-circuiting and recompute all Level 1-3 hashes"}
                   :show-suppressed {:coerce :boolean :desc "Display suppressed outer-churn items in human output"}
                   :no-suppress {:coerce :boolean :desc "Disable outer_churn: suppress globally and evaluate raw ambient-update"}})
   "snapshot-check" {:project {:ref "<dir>" :desc "Project directory (default .)"}
                     :config {:ref "<file>" :desc "Override citena.yaml configuration path"}
                     :sources {:ref "<file>" :desc "Override sources.yaml path"}
                     :citations {:ref "<file>" :desc "Override citations.yaml path"}
                     :document {:ref "<file>" :desc "Override Hybrid B or IR document path"}
                     :source {:ref "<ID=PATH>" :coerce [] :desc "Read-only baseline source directory mapping (repeatable)"}
                     :allow-store-root {:ref "<path>" :coerce [] :desc "Declared read-only /nix/store symlink root (repeatable)"}
                     :source-id {:ref "<ID>" :coerce :string :desc "Target source_id from sources.yaml"}
                     :path {:ref "<rel>" :coerce :string :desc "Relative source path (optional when inherited from SourceEntry)"}
                     :candidate {:ref "<file>" :coerce :string :desc "Offline candidate UTF-8 snapshot file to evaluate"}
                     :kernel-only {:coerce :boolean :desc "Gate updates strictly on Level 2/3 kernel changes (ignore outer-churn-only)"}
                     :show-private {:coerce :boolean :desc "Disable private witness redaction"}
                     :format {:ref "<human|json>" :default "human" :desc "Output format"}
                     :help {:coerce :boolean :alias :h :desc "Show help"}}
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
                    :help {:coerce :boolean :alias :h :desc "Show help"}}
   "pin" {:file {:ref "<path>" :coerce :string :desc "Direct offline UTF-8 source file path"}
          :config {:ref "<file>" :coerce :string :desc "Optional citena.yaml configuration path for drift.profiles overrides"}
          :sources {:ref "<file>" :coerce :string :desc "Optional sources.yaml catalog for volatility profile and policy resolution"}
          :source {:ref "<ID=PATH>" :coerce [:string] :desc "Read-only source directory mapping (repeatable)"}
          :source-id {:ref "<ID>" :coerce :string :desc "Source ID for emitted citation (required with --source, --sources, and for pinning with --file)"}
          :path {:ref "<relpath>" :coerce :string :desc "Relative path inside --source root (or optional citation path with --file)"}
          :allow-store-root {:ref "<path>" :coerce [:string] :desc "Declared read-only /nix/store symlink root (repeatable)"}
          :container-kind {:ref "<kind>" :coerce :string :desc "Markdown container kind (heading_section|paragraph|list_item|blockquote|fenced_code|table)"}
          :heading-path {:ref "<heading>" :coerce [:string] :desc "Markdown heading path segment (repeatable)"}
          :index {:ref "<N>" :coerce :long :desc "0-based Markdown container index"}
          :lang {:ref "<lang>" :coerce :string :desc "Fenced code block language filter"}
          :container-occurrence {:ref "<N>" :coerce :long :desc "1-based container occurrence"}
          :html-selector {:ref "<css>" :coerce :string :desc "Standard CSS selector for html_element container"}
          :exclude {:ref "<css>" :coerce [:string] :desc "Standard CSS selector for excluded descendant widget (repeatable)"}
          :inherit-exclude {:coerce :boolean :desc "Inherit policy html_exclude selectors (pass --no-inherit-exclude or --inherit-exclude=false to opt out)"}
          :output-scope-file {:ref "<file>" :coerce :string :desc "YAML or JSON file declaring an output_scope map"}
          :scope-pointer {:ref "<ptr>" :coerce :string :desc "RFC 6901 JSON Pointer for json_pointer output_scope"}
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
          :format {:ref "<yaml|json|human>" :coerce :string :default "yaml" :desc "Output format"}
          :help {:coerce :boolean :alias :h :desc "Show help"}}})

(def ^:private default-allowed-formats
  #{"human" "json"})

(def ^:private subcommand-allowed-formats
  {"pin" #{"human" "json" "yaml"}})

(def ^:private subcommand-summaries
  {"verify" "Verify graph, drift, watch gaps, synth.lock.json, and ledgers offline"
   "build" "Compose and atomically emit output artifacts (or --check)"
   "drift" "Inspect 4-state citation drift and watch gaps"
   "recover" "Propose non-mutating heuristic re-anchors"
   "pin" "Inspect minimal kernels and emit verified YAML 1.2 or JSON citation snippets"
   "snapshot-check" "Evaluate an offline candidate snapshot against scoped source kernels"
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
   ["pin" "pin"]
   ["snapshot-check" "snapshot check"]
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
                      "snapshot-check" "snapshot check"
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

(defn- snapshot-usage-text
  []
  (str "Usage: citena snapshot <check> [options]\n\n"
       "Subcommands:\n"
       "  check  " (get subcommand-summaries "snapshot-check") "\n\n"
       "Run 'citena snapshot check --help' for options.\n"))

(defn- format-expected-label
  [allowed-formats]
  (let [ordered (vec (sort allowed-formats))]
    (case (count ordered)
      1 (first ordered)
      2 (str (first ordered) " or " (second ordered))
      (str (string/join ", " (pop ordered)) ", or " (peek ordered)))))

(defn- parse-subcommand-opts
  ([spec raw-args]
   (parse-subcommand-opts spec raw-args default-allowed-formats))
  ([spec raw-args allowed-formats]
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
                (not (contains? allowed-formats (:format parsed))))
         (result/err :cli/invalid-format
                     (str "Invalid --format value (expected " (format-expected-label allowed-formats) "): "
                          (:format parsed)))
         (result/ok parsed))))))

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

(defn- resolve-cli-show-suppressed
  [opts raw-project]
  (cond
    (contains? opts :show-suppressed) (boolean (:show-suppressed opts))
    (some? (get-in raw-project [:defaults :drift :show_suppressed]))
    (boolean (get-in raw-project [:defaults :drift :show_suppressed]))
    (some? (get-in raw-project [:defaults "drift" "show_suppressed"]))
    (boolean (get-in raw-project [:defaults "drift" "show_suppressed"]))
    :else (boolean (:show_suppressed (defaults/section :drift)))))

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
  [v show-suppressed?]
  (let [d-sum (get-in v [:drift :summary])
        s-sum (get-in v [:synth :summary])
        sup-n (:suppressed_outer_churn d-sum 0)
        suppressed-items (when (and show-suppressed? (not (:drift_skipped? v)))
                           (filterv :outer_churn_suppressed (get-in v [:drift :results])))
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
                " watch-gaps=" (:watch_gaps d-sum 0)
                (when (pos? sup-n) (str " (suppressed-outer=" sup-n ")"))
                "\n"
                (string/join
                 ""
                 (for [item suppressed-items]
                   (str "  - " (:source_id item)
                        (when-let [cid (:citation_id item)] (str " (" cid ")"))
                        ": " (name (:status item))
                        " [" (name (:reason item)) "]\n")))))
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
  [report show-suppressed?]
  (let [s (:summary report)
        sup-n (:suppressed_outer_churn s 0)
        visible-items (if show-suppressed?
                        (:results report)
                        (remove :outer_churn_suppressed (:results report)))]
    (str "drift: total=" (:total s 0)
         " fresh=" (:fresh s 0)
         " ambient-update=" (:ambient-update s 0)
         " context-drift=" (:context-drift s 0)
         " quote-drift=" (:quote-drift s 0)
         " unanchored=" (:unanchored s 0)
         " failed=" (:failed s 0)
         " watch-gaps=" (:watch_gaps s 0)
         (when (pos? sup-n) (str " (suppressed-outer=" sup-n ")"))
         "\n"
         (string/join
          ""
          (for [item visible-items]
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
                       show-suppressed? (resolve-cli-show-suppressed opts raw-project)
                       res (api/verify raw-project
                                       (-> {:strict? (resolve-cli-strict opts raw-project)
                                            :skip-drift? (boolean (or (:no-drift opts) (:graph-only opts)))
                                            :public-only? (boolean (:public-only opts))
                                            :show-suppressed? show-suppressed?
                                            :no-suppress? (boolean (:no-suppress opts))
                                            :source-store source-store
                                            :source-inventory source-inventory}
                                           (assoc-cli-show-private opts)
                                           (cond-> (:full-audit opts) (assoc :full-audit true)
                                                   (some? (:as-of opts)) (assoc :as-of (:as-of opts))
                                                   (some? (:target-release opts)) (assoc :target-release (:target-release opts)))))]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [v (:value res)]
                       {:exit (:exit_code v)
                        :out (if (= "json" fmt) (format-json v) (human-verify v show-suppressed?))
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
                       show-suppressed? (resolve-cli-show-suppressed opts raw-project)
                       res (api/drift raw-project
                                      (-> {:strict? strict?
                                           :show-suppressed? show-suppressed?
                                           :no-suppress? (boolean (:no-suppress opts))
                                           :source-store source-store
                                           :source-inventory source-inventory}
                                          (assoc-cli-show-private opts)
                                          (cond-> (:full-audit opts) (assoc :full-audit true))))]
                   (if (result/err? res)
                     (error-response fmt (:errors res))
                     (let [report (:value res)
                           failed? (or (pos? (get-in report [:summary :failed] 0))
                                       (and (:strict report)
                                            (pos? (get-in report [:summary :watch_gaps] 0))))]
                       {:exit (if failed? exit-check-failed exit-ok)
                        :out (if (= "json" fmt) (format-json report) (human-drift report show-suppressed?))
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
    :scope/json-pointer-not-found
    :pin/auto-borders-ambiguous})

(defn- pin-error-response
  [fmt errors]
  (let [exit (if (and (seq errors)
                      (every? #(contains? pin-match-failure-codes (:code %)) errors))
               exit-check-failed
               exit-usage-or-io)]
    (merge {:exit exit}
           (format-error-output fmt errors))))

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
        has-ptr? (some? (:scope-pointer opts))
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
        mode-count (count (filter true? [has-file? has-ptr? has-cols? has-border?]))]
    (cond
      (> mode-count 1)
      (result/err :cli/conflicting-flags
                  "Specify at most one output_scope mode (--output-scope-file, --scope-pointer, --scope-columns, or --scope-start/--scope-end)")

      has-file?
      (let [fp (:output-scope-file opts)
            lower (string/lower-case fp)
            read-res (if (or (string/ends-with? lower ".yaml")
                             (string/ends-with? lower ".yml"))
                       (fs/read-yaml-file fp)
                       (fs/read-json-file fp))]
        (result/bind read-res
                     (fn [raw]
                       (let [decoded (schema/decode :citena/OutputScope raw)]
                         (schema/validate :citena/OutputScope decoded)))))

      has-ptr?
      (let [scope {:kind :json_pointer
                   :pointer (:scope-pointer opts)}]
        (schema/validate :citena/OutputScope scope))

      has-cols?
      (let [cols (parse-columns-flag (:scope-columns opts))]
        (if (empty? cols)
          (result/err :cli/invalid-args "columns output_scope requires --scope-columns")
          (result/bind
           (parse-header-row-flag (:scope-header-row opts))
           (fn [hdr]
             (let [raw-delim (or (:scope-delimiter opts) "whitespace")
                   delim (if (= "whitespace" raw-delim) :whitespace raw-delim)
                   raw-join (:scope-join opts)
                   scope (cond-> {:kind :columns
                                  :delimiter delim
                                  :columns cols}
                           (some? hdr) (assoc :header_row hdr)
                           (some? (:scope-key-column opts))
                           (assoc :key_column (parse-column-token (:scope-key-column opts)))
                           (some? (:scope-row-key opts))
                           (assoc :row_key (:scope-row-key opts))
                           (some? raw-join)
                           (assoc :join (keyword raw-join)))]
               (schema/validate :citena/OutputScope scope))))))

      has-border?
      (if (or (string/blank? (:scope-start opts))
              (string/blank? (:scope-end opts)))
        (result/err :cli/invalid-args
                    "border_section output_scope requires both --scope-start and --scope-end")
        (let [scope (cond-> {:kind :border_section
                             :start (:scope-start opts)
                             :end (:scope-end opts)}
                      (some? (:scope-prefix opts)) (assoc :prefix (:scope-prefix opts))
                      (some? (:scope-suffix opts)) (assoc :suffix (:scope-suffix opts))
                      (some? (:scope-occurrence opts)) (assoc :occurrence (:scope-occurrence opts)))]
          (schema/validate :citena/OutputScope scope)))

      :else
      (result/ok nil))))

(def ^:private markdown-container-kinds-str
  #{"heading_section" "paragraph" "list_item" "blockquote" "fenced_code" "table"})

(defn- build-pin-container
  [opts]
  (let [has-html? (some? (:html-selector opts))
        has-excl? (boolean (seq (:exclude opts)))
        has-inherit-flag? (contains? opts :inherit-exclude)
        has-md? (boolean (or (some? (:container-kind opts))
                             (seq (:heading-path opts))
                             (some? (:index opts))
                             (some? (:lang opts))))
        list-mode? (boolean (:list-containers opts))]
    (cond
      (and has-excl? (not has-html?))
      (result/err :cli/invalid-args "--exclude requires --html-selector")

      (and has-inherit-flag? (not has-html?))
      (result/err :cli/invalid-args "--inherit-exclude requires --html-selector")

      (and (or has-html? has-excl?) has-md?)
      (result/err :cli/conflicting-flags
                  "Cannot combine --html-selector/--exclude with Markdown container flags (--container-kind, --heading-path, --index, --lang)")

      has-html?
      (result/ok
       (cond-> {:kind :html_element
                :selector (:html-selector opts)}
         has-excl? (assoc :exclude (vec (:exclude opts)))
         (false? (:inherit-exclude opts)) (assoc :inherit_exclude false)
         (some? (:container-occurrence opts)) (assoc :occurrence (:container-occurrence opts))))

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
           (cond-> {}
             (some? ck) (assoc :kind (keyword ck))
             (seq (:heading-path opts)) (assoc :heading_path (vec (:heading-path opts)))
             (some? (:index opts)) (assoc :index (:index opts))
             (some? (:lang opts)) (assoc :lang (:lang opts))
             (some? (:container-occurrence opts)) (assoc :occurrence (:container-occurrence opts))))))

      (some? (:container-occurrence opts))
      (result/err :cli/invalid-args
                  "--container-occurrence requires --html-selector or --container-kind")

      :else
      (result/ok nil))))

(defn- build-pin-span
  [opts]
  (let [has-any? (or (some? (:exact opts))
                     (some? (:start opts))
                     (some? (:end opts))
                     (some? (:prefix opts))
                     (some? (:suffix opts))
                     (some? (:occurrence opts))
                     (some? (:match-mode opts)))]
    (when has-any?
      (cond-> {}
        (some? (:exact opts)) (assoc :exact (:exact opts))
        (some? (:start opts)) (assoc :start (:start opts))
        (some? (:end opts)) (assoc :end (:end opts))
        (some? (:prefix opts)) (assoc :prefix (:prefix opts))
        (some? (:suffix opts)) (assoc :suffix (:suffix opts))
        (some? (:occurrence opts)) (assoc :occurrence (:occurrence opts))
        (some? (:match-mode opts)) (assoc :match_mode (keyword (:match-mode opts)))))))

(defn- load-pin-policy-inputs
  [opts]
  (let [cfg-res (if-let [cfg-path (:config opts)]
                  (result/bind (fs/read-yaml-file cfg-path)
                               #(defaults/resolve-config %))
                  (result/ok nil))
        sources-res (if-let [sources-path (:sources opts)]
                      (if (string/blank? (:source-id opts))
                        (result/err :cli/missing-source-id
                                    "citena pin with --sources requires --source-id <ID>")
                        (result/bind
                         (fs/read-yaml-file sources-path)
                         (fn [raw]
                           (let [decoded (schema/decode :citena/SourcesCatalog raw)]
                             (result/map-error-path
                              (schema/validate :citena/SourcesCatalog decoded)
                              [:sources])))))
                      (result/ok nil))]
    (cond
      (result/err? cfg-res) cfg-res
      (result/err? sources-res) sources-res
      :else
      (result/ok {:sources-catalog (:value sources-res)
                  :base-profiles (get-in (:value cfg-res) [:drift :profiles])
                  :max-ignore-span-chars (get-in (:value cfg-res) [:limits :max_ignore_span_chars])}))))

(defn- load-pin-source-bytes
  [opts inspect-only? sources-catalog]
  (let [has-file? (some? (:file opts))
        has-source? (boolean (seq (:source opts)))
        catalog-entry (when (and sources-catalog (some? (:source-id opts)))
                        (get-in sources-catalog [:sources (:source-id opts)]))]
    (cond
      (and has-file? has-source?)
      (result/err :cli/conflicting-flags
                  "Specify either --file or --source, not both")

      (and (not has-file?) (not has-source?))
      (result/err :cli/missing-source
                  "citena pin requires either --file <PATH> or --source <ID=DIR> --source-id <ID> --path <RELPATH>")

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
               (let [raw-bytes (source-store sid rel-path)]
                 (if (nil? raw-bytes)
                   (result/err :fs/not-found
                               (str "Source file not found under --source " sid ": " rel-path))
                   (result/ok {:bytes raw-bytes
                               :source-id sid
                               :path rel-path})))))))))))

(defn- format-ignore-span-counts
  [counts]
  (when (seq counts)
    (string/join ", "
                 (map #(str (pr-str (:start %)) ".." (pr-str (:end %))
                            "(max=" (:max_chars %) "):" (:matches %))
                      counts))))

(defn- human-pin-inspect
  [insp]
  (let [mode (:mode insp)
        header (str "snapshot_sha256: " (:snapshot_sha256 insp) "\n"
                    (when-let [oc (get-in insp [:effective_policy :outer_churn])]
                      (str "effective_policy: outer_churn=" (name oc) "\n"))
                    (when (seq (:effective_exclude insp))
                      (str "effective_exclude: " (string/join ", " (:effective_exclude insp)) "\n"))
                    (when-let [isc (format-ignore-span-counts (:ignore_span_counts insp))]
                      (str "ignore_spans: " isc "\n"))
                    (when (:container_exact_sha256 insp)
                      (str "container_exact_sha256: " (:container_exact_sha256 insp) "\n"))
                    (when (:container_norm_sha256 insp)
                      (str "container_norm_sha256: " (:container_norm_sha256 insp) "\n"))
                    (when (:quote_sha256 insp)
                      (str "quote_sha256: " (:quote_sha256 insp) "\n")))]
    (case mode
      :markdown_document
      (str header
           "containers: " (count (:containers insp)) "\n"
           (string/join
            ""
            (for [c (:containers insp)]
              (str "  - " (name (:kind c))
                   (when (seq (:heading_path c))
                     (str " [" (string/join "/" (:heading_path c)) "]"))
                   (when (some? (:index c)) (str " #" (:index c)))
                   (when (some? (:lang c)) (str " (" (:lang c) ")"))
                   " bytes=" (:byte_start c) ".." (:byte_end c)
                   " preview=" (pr-str (:text_preview c))
                   "\n"))))

      :html_element
      (if (contains? insp :occurrences)
        (str header
             "selector: " (:selector insp) " (matches=" (:match_count insp) ")\n"
             (string/join
              ""
              (for [occ (:occurrences insp)]
                (str "  - occurrence " (:occurrence occ)
                     " valid=" (:valid occ)
                     " bytes=" (:byte_start occ) ".." (:byte_end occ)
                     (when (seq (:exclude_counts occ))
                       (str " excludes="
                            (string/join ", "
                                         (map #(str (:selector %) ":" (:matches %))
                                              (:exclude_counts occ)))))
                     (when-let [isc (format-ignore-span-counts (:ignore_span_counts occ))]
                       (str " ignore_spans=" isc))
                     "\n"
                     (if (:valid occ)
                       (str "    kernel: " (pr-str (:rendered_text occ)) "\n")
                       (str "    error: " (get-in occ [:error :message]) "\n"))))))
        (str header
             "selector: " (get-in insp [:container :selector])
             " (occurrence=" (:occurrence insp) "/" (:match_count insp) ")\n"
             (when (seq (:exclude_counts insp))
               (str "excludes: "
                    (string/join ", "
                                 (map #(str (:selector %) ":" (:matches %))
                                      (:exclude_counts insp)))
                    "\n"))
             "--- kernel ---\n"
             (:kernel_text insp)
             "\n"))

      (str header
           (when (:container insp)
             (str "container: " (pr-str (:container insp)) "\n"))
           (when (:output_scope insp)
             (str "output_scope: " (pr-str (:output_scope insp)) "\n"))
           "--- kernel ---\n"
           (:kernel_text insp)
           "\n"))))

(defn- human-pin-result
  [pin-val yaml-str]
  (let [insp (:inspect pin-val)]
    (str "snapshot_sha256: " (:snapshot_sha256 pin-val) "\n"
         (when (:container_exact_sha256 insp)
           (str "container_exact_sha256: " (:container_exact_sha256 insp) "\n"))
         (when (:container_norm_sha256 insp)
           (str "container_norm_sha256: " (:container_norm_sha256 insp) "\n"))
         (when (seq (:exclude_counts insp))
           (str "excludes: "
                (string/join ", "
                             (map #(str (:selector %) ":" (:matches %))
                                  (:exclude_counts insp)))
                "\n"))
         (when-let [isc (format-ignore-span-counts (:ignore_span_counts insp))]
           (str "ignore_spans: " isc "\n"))
         "--- kernel ---\n"
         (:kernel_text insp) "\n"
         "--- citation ---\n"
         yaml-str)))

(defn- handle-pin
  [raw-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "pin")
                                        raw-args
                                        (get subcommand-allowed-formats "pin"))]
    (if (result/err? opts-res)
      (error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (cond
          (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "pin") :err ""}

          (and (:list-containers opts) (:preview opts))
          (error-response fmt [(result/error :cli/conflicting-flags
                                             "Specify either --list-containers or --preview, not both")])

          :else
          (run-handler-with-fmt
           fmt
           (fn []
             (let [inspect-only? (boolean (or (:list-containers opts) (:preview opts)))
                   pol-res (load-pin-policy-inputs opts)]
               (if (result/err? pol-res)
                 (pin-error-response fmt (:errors pol-res))
                 (let [{:keys [sources-catalog base-profiles max-ignore-span-chars]} (:value pol-res)
                       src-res (load-pin-source-bytes opts inspect-only? sources-catalog)]
                   (if (result/err? src-res)
                     (pin-error-response fmt (:errors src-res))
                     (let [{:keys [bytes source-id path]} (:value src-res)
                           scope-res (build-pin-output-scope opts)
                           cont-res (build-pin-container opts)
                           prep-errs (vec (concat (when (result/err? scope-res) (:errors scope-res))
                                                  (when (result/err? cont-res) (:errors cont-res))))]
                       (if (seq prep-errs)
                         (pin-error-response fmt prep-errs)
                         (let [output-scope (:value scope-res)
                               container (:value cont-res)
                               policy-opts (cond-> {}
                                             (some? sources-catalog) (assoc :sources-catalog sources-catalog)
                                             (some? source-id) (assoc :source-id source-id)
                                             (some? base-profiles) (assoc :base-profiles base-profiles)
                                             (some? max-ignore-span-chars) (assoc :max-ignore-span-chars max-ignore-span-chars))]
                           (if inspect-only?
                             (let [insp-opts (merge policy-opts
                                                    (cond-> {:list-containers? (boolean (:list-containers opts))
                                                             :preview? (boolean (:preview opts))}
                                                      (some? output-scope) (assoc :output_scope output-scope)
                                                      (some? container) (assoc :container container)
                                                      (some? (:match-mode opts)) (assoc :match_mode (keyword (:match-mode opts)))))
                                   insp-res (api/inspect-source bytes insp-opts)]
                               (if (result/err? insp-res)
                                 (pin-error-response fmt (:errors insp-res))
                                 (let [insp-val (:value insp-res)]
                                   (case fmt
                                     "json" {:exit exit-ok :out (format-json insp-val) :err ""}
                                     "human" {:exit exit-ok :out (human-pin-inspect insp-val) :err ""}
                                     (let [emitted (yaml/emit-string insp-val)]
                                       (if (result/err? emitted)
                                         (pin-error-response fmt (:errors emitted))
                                         {:exit exit-ok :out (:value emitted) :err ""}))))))
                             (let [span (build-pin-span opts)
                                   pin-spec (cond-> {:source_id source-id
                                                     :mode (keyword (:mode opts))
                                                     :auto-borders (boolean (:auto-borders opts))}
                                              (some? path) (assoc :path path)
                                              (some? output-scope) (assoc :output_scope output-scope)
                                              (some? container) (assoc :container container)
                                              (some? span) (assoc :span span))
                                   pin-res (api/pin bytes pin-spec policy-opts)]
                               (if (result/err? pin-res)
                                 (pin-error-response fmt (:errors pin-res))
                                 (let [pin-val (:value pin-res)]
                                   (case fmt
                                     "json" {:exit exit-ok :out (format-json pin-val) :err ""}
                                     (let [emitted (yaml/emit-string (:citation pin-val))]
                                       (if (result/err? emitted)
                                         (pin-error-response fmt (:errors emitted))
                                         {:exit exit-ok
                                          :out (if (= "human" fmt)
                                                 (human-pin-result pin-val (:value emitted))
                                                 (:value emitted))
                                          :err ""})))))))))))))))))))))

(defn- snapshot-error-response
  [fmt errors]
  (merge {:exit exit-usage-or-io}
         (format-error-output fmt errors)))

(defn- human-snapshot-check
  [report]
  (str "snapshot check: " (name (:verdict report))
       " (should_update=" (boolean (:should_update report))
       ", raw_changed=" (boolean (:raw_changed report))
       ", kernel_changed=" (boolean (:kernel_changed report)) ")\n"
       "source: " (:source_id report)
       (when-let [p (:path report)] (str " (" p ")")) "\n"
       "observed_file_sha256: " (:observed_file_sha256 report) "\n"
       (when-let [bf (:baseline_file_sha256 report)]
         (str "baseline_file_sha256: " bf "\n"))
       (when-let [ok (:observed_kernel_sha256 report)]
         (str "observed_kernel_sha256: " ok "\n"))
       (when-let [bk (:baseline_kernel_sha256 report)]
         (str "baseline_kernel_sha256: " bk "\n"))
       "citations: " (:citations_checked report) " checked, "
       (count (:affected_citation_ids report)) " affected\n"
       (when-let [msg (:message report)]
         (str "message: " msg "\n"))
       (string/join
        ""
        (for [item (:results report)]
          (str "  - " (or (:citation_id item) (:source_id item))
               ": " (name (:status item))
               " [" (name (:reason item)) "]\n")))))

(defn- handle-snapshot-check
  [rest-args]
  (let [opts-res (parse-subcommand-opts (get subcommand-specs "snapshot-check") rest-args)]
    (if (result/err? opts-res)
      (snapshot-error-response "human" (:errors opts-res))
      (let [opts (:value opts-res)
            fmt (:format opts)]
        (cond
          (:help opts)
          {:exit exit-ok :out (subcommand-usage-text "snapshot-check") :err ""}

          (string/blank? (:source-id opts))
          (snapshot-error-response fmt [(result/error :cli/missing-source-id
                                                      "snapshot check requires --source-id <ID>")])

          (string/blank? (:candidate opts))
          (snapshot-error-response fmt [(result/error :cli/missing-candidate
                                                      "snapshot check requires --candidate <file>")])

          :else
          (try
            (let [path-res (if (some? (:path opts))
                             (sources/validate-relative-path (:path opts))
                             (result/ok nil))]
              (if (result/err? path-res)
                (snapshot-error-response fmt (:errors path-res))
                (let [loaded-res (load-project-and-sources opts false)]
                  (if (result/err? loaded-res)
                    (snapshot-error-response fmt (:errors loaded-res))
                    (let [{:keys [raw-project source-store]} (:value loaded-res)
                          cfg-res (defaults/resolve-config (:defaults raw-project))]
                      (if (result/err? cfg-res)
                        (snapshot-error-response fmt (:errors cfg-res))
                        (let [max-bytes (get-in (:value cfg-res) [:limits :max_file_bytes])
                              cand-res (sources/read-candidate-bytes
                                        (:candidate opts)
                                        {:allowed-store-roots (:allow-store-root opts)
                                         :max-file-bytes max-bytes})]
                          (if (result/err? cand-res)
                            (snapshot-error-response fmt (:errors cand-res))
                            (let [check-res (api/check-snapshot
                                             raw-project
                                             (:value cand-res)
                                             (-> {:source-id (:source-id opts)
                                                  :kernel-only? (boolean (:kernel-only opts))
                                                  :source-store source-store}
                                                 (assoc-cli-show-private opts)
                                                 (cond-> (some? (:value path-res))
                                                   (assoc :path (:value path-res)))))]
                              (if (result/err? check-res)
                                (snapshot-error-response fmt (:errors check-res))
                                (let [report (:value check-res)]
                                  {:exit (if (:should_update report) exit-check-failed exit-ok)
                                   :out (if (= "json" fmt)
                                          (format-json report)
                                          (human-snapshot-check report))
                                   :err ""})))))))))))
            (catch clojure.lang.ExceptionInfo ex
              (if-let [err (:citena/containment-error (ex-data ex))]
                (snapshot-error-response fmt [err])
                (snapshot-error-response fmt [(result/error :cli/error (.getMessage ex))])))))))))

(defn- handle-snapshot
  [raw-args]
  (let [[sub & rest-args] raw-args]
    (case sub
      (nil "-h" "--help" "help")
      {:exit exit-ok :out (snapshot-usage-text) :err ""}

      "check" (handle-snapshot-check rest-args)

      (snapshot-error-response "human" [(result/error :cli/unknown-subcommand
                                                      (str "Expected 'citena snapshot check', got: "
                                                           (pr-str sub)))]))))

(def ^:private dispatch-table
  {"verify" handle-verify
   "build" handle-build
   "drift" handle-drift
   "recover" handle-recover
   "pin" handle-pin
   "snapshot" handle-snapshot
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
