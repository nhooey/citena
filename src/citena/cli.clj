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
   [babashka.fs :as bfs]
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.capture-cmd :as capture-cmd]
   [citena.shell.fs :as fs]
   [citena.shell.parser-worker :as parser-worker]
   [citena.shell.proc :as proc]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
   [citena.utf8 :as utf8]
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
               (format-json chk)
               (if (:up-to-date? chk) check-ok check-fail))
        :err ""}))
    (result->cli-response
     fmt
     (fs/write-outputs-atomically! out-dir files)
     (fn [wr]
       {:exit exit-ok
        :out (if (= "json" fmt)
               (format-json wr)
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

(def ^:private project-base-spec
  {:project {:ref "<dir>" :desc "Project directory (default .)"}
   :config {:ref "<file>" :desc "Override citena.yaml configuration path"}
   :source {:ref "<ID=PATH>" :coerce [] :desc "Read-only source directory mapping (repeatable)"}
   :document {:ref "<file>" :desc "Override Hybrid B or IR document path"}
   :sources {:ref "<file>" :desc "Override sources.yaml path"}
   :citations {:ref "<file>" :desc "Override citations.yaml path"}
   :frontend {:ref "<id>" :coerce :string :desc "Authoring frontend ID (yaml-tree|manifests)"}
   :parser-worker {:ref "<FMT=CMD>" :coerce [:string] :desc "External NDJSON parser worker command (repeatable)"}
   :allow-store-root {:ref "<path>" :coerce [] :desc "Declared read-only /nix/store symlink root (repeatable)"}
   :show-private {:coerce :boolean :desc "Disable private witness redaction"}
   :format default-format-opt})

(def ^:private common-spec
  (merge project-base-spec
         {:ledger {:ref "<file>" :coerce [] :desc "Observation ledger path (repeatable)"}
          :lock {:ref "<file>" :desc "Override synth.lock.json path"}
          :watch {:ref "<file>" :desc "Override watch.yaml path"}}))

(def ^:private ledger-eval-spec
  {:as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger expiration checks"}
   :target-release {:ref "<ver>" :desc "Target release version for release_range checks"}})

(def ^:private drift-audit-spec
  {:strict {:coerce :boolean :desc "Escalate context-drift and watch gaps to exit 1"}
   :full-audit {:coerce :boolean :desc "Disable layered short-circuiting and recompute all Level 1-3 hashes"}
   :show-suppressed {:coerce :boolean :desc "Display suppressed outer-churn items in human output"}
   :no-suppress {:coerce :boolean :desc "Disable outer_churn: suppress globally and evaluate raw ambient-update"}})

(defn- non-blank-required-spec
  [ref desc missing-msg]
  {:ref ref
   :coerce :string
   :require true
   :desc desc
   :validate {:pred (complement string/blank?)
              :ex-msg (constantly missing-msg)}})

(def ^:private pin-spec
  {:file {:ref "<path>" :coerce :string :desc "Direct offline UTF-8 source file path"}
   :url {:ref "<url>" :coerce :string :desc "Out-of-band URL to route and capture before offline pinning (requires --out-dir)"}
   :out-dir {:ref "<dir>" :coerce :string :desc "Target directory for vendored canonical snapshot (used with --url)"}
   :capture-cmd {:ref "<PROV=CMD>" :coerce [:string] :desc "Allowlisted out-of-band capture plugin command (repeatable, used with --url)"}
   :env-allow {:ref "<VAR>" :coerce [:string] :desc "Additional allowlisted env/secret variable name for capture plugin (repeatable)"}
   :project {:ref "<dir>" :coerce :string :desc "Optional project directory for citena.yaml routes/capture limits (used with --url)"}
   :user-config {:ref "<file>" :coerce :string :desc "Override user config.yaml path (default $XDG_CONFIG_HOME/citena/config.yaml)"}
   :config {:ref "<file>" :coerce :string :desc "Optional citena.yaml configuration path for drift.profiles overrides"}
   :sources {:ref "<file>" :coerce :string :desc "Optional sources.yaml catalog for volatility profile and policy resolution"}
   :source {:ref "<ID=PATH>" :coerce [:string] :desc "Read-only source directory mapping (repeatable)"}
   :source-id {:ref "<ID>" :coerce :string :desc "Source ID for emitted citation (required with --source, --sources, and for pinning with --file)"}
   :path {:ref "<relpath>" :coerce :string :desc "Relative path inside --source root (or optional citation path with --file)"}
   :allow-store-root {:ref "<path>" :coerce [:string] :desc "Declared read-only /nix/store symlink root (repeatable)"}
   :parser-worker {:ref "<FMT=CMD>" :coerce [:string] :desc "External NDJSON parser worker command (repeatable)"}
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
   :format (format-option-spec #{"human" "json" "yaml"} "yaml" "<yaml|json|human>")})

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
                   :watch (:watch opts)}]
    (result/let-ok [raw-project (fs/read-project-dir (or (:project opts) ".") file-opts)
                    :let [include-inventory? (and need-inventory?
                                                  (or (some? (:watch-yaml raw-project))
                                                      (boolean (seq (:watch raw-project)))))]
                    {:keys [source-store inventory]}
                    (if (seq (:source opts))
                      (sources/open-source-store (:source opts)
                                                 {:allowed-store-roots (:allow-store-root opts)
                                                  :include-inventory? include-inventory?})
                      (result/ok {:source-store nil :inventory {}}))]
      (result/ok {:raw-project raw-project
                  :source-store source-store
                  :source-inventory inventory}))))

(defn- format-drift-summary-line
  [s include-failed?]
  (let [sup-n (:suppressed_outer_churn s 0)]
    (str "drift: total=" (:total s 0)
         " fresh=" (:fresh s 0)
         " ambient-update=" (:ambient-update s 0)
         " context-drift=" (:context-drift s 0)
         " quote-drift=" (:quote-drift s 0)
         " unanchored=" (:unanchored s 0)
         (when include-failed? (str " failed=" (:failed s 0)))
         " watch-gaps=" (:watch_gaps s 0)
         (when (pos? sup-n) (str " (suppressed-outer=" sup-n ")"))
         "\n")))

(defn- format-drift-item-line
  [item include-rejected-alert?]
  (str "  - " (:source_id item)
       (when-let [cid (:citation_id item)] (str " (" cid ")"))
       ": " (name (:status item))
       " [" (name (:reason item)) "]"
       (when (and include-rejected-alert? (:rejected_alert item)) " [REJECTED-ALERT]")
       "\n"))

(defn- format-policy-finding-line
  [{:keys [severity code path message]}]
  (str "  - [" (name severity) "] " (format-error-code code)
       (when (seq path) (str " " (string/join "." (map #(if (keyword? %) (name %) (str %)) path))))
       ": " message "\n"))

(defn- human-verify
  [v show-suppressed?]
  (let [d-sum (get-in v [:drift :summary])
        s-sum (get-in v [:synth :summary])
        suppressed-items (when (and show-suppressed? (not (:drift_skipped? v)))
                           (filterv :outer_churn_suppressed (get-in v [:drift :results])))
        unused (:unused_witnesses v)
        findings (:policy_findings v)]
    (str (if (:passed? v) "verify: OK" "verify: FAILED")
         " (strict=" (boolean (:strict? v)) ")\n"
         (if (:drift_skipped? v)
           (str "drift: skipped watch-gaps=" (:watch_gaps d-sum 0) "\n")
           (str (format-drift-summary-line d-sum false)
                (string/join "" (map #(format-drift-item-line % false) suppressed-items))))
         "synth: total=" (:total s-sum 0)
         " fresh=" (:fresh s-sum 0) "\n"
         "ledgers: " (count (:ledgers v))
         (when (seq unused)
           (str "\nwarnings: " (count unused) " unused witness(es): "
                (string/join ", " (map :source_id unused))))
         (when (seq findings)
           (let [err-n (count (filter #(= :error (:severity %)) findings))
                 warn-n (count (filter #(= :warning (:severity %)) findings))
                 info-n (count (filter #(= :info (:severity %)) findings))]
             (str "\npolicy findings: " (count findings)
                  " (error=" err-n " warning=" warn-n " info=" info-n ")\n"
                  (string/trimr (string/join "" (map format-policy-finding-line findings))))))
         (when (seq (:failures v))
           (str "\nfailures: " (string/join ", " (map format-error-code (:failures v)))))
         "\n")))

(defn- human-drift
  [report show-suppressed?]
  (let [visible-items (if show-suppressed?
                        (:results report)
                        (remove :outer_churn_suppressed (:results report)))]
    (str (format-drift-summary-line (:summary report) true)
         (string/join "" (map #(format-drift-item-line % true) visible-items)))))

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
                                          :skip-drift? (boolean (or (:no-drift opts) (:graph-only opts)))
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
      :out (if (= "json" fmt) (format-json v) (human-verify v show-suppressed?))
      :err ""})))

(defn- build-error-response
  [fmt errs]
  (if (some #(= :compose/missing-synth-output (:code %)) errs)
    (merge {:exit exit-check-failed} (format-error-output fmt errs))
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
                              :write-human-fn (fn [wr]
                                                (str "build: wrote " (count (:written wr))
                                                     ", unchanged " (count (:unchanged wr))
                                                     " under " (:out-dir wr) "\n"))}))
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
        :out (if (= "json" fmt) (format-json report) (human-drift report show-suppressed?))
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
      :out (if (= "json" fmt) (format-json v) (human-recover v))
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
                 (format-json (select-keys val [:updated_ids :reused_ids :lock]))
                 (str "synth: updated " (count (:updated_ids val))
                      ", reused " (count (:reused_ids val)) "\n"))
          :err ""}
         {:exit (if (:up_to_date? val) exit-ok exit-check-failed)
          :out (if (= "json" fmt) (format-json val) (human-synth-plan val))
          :err ""})))))

(def ^:private pair-quote-preview-max-chars 60)

(defn- single-line-cell
  [s]
  (let [cleaned (-> (or s "")
                    str
                    (string/replace #"[\r\n\t]+" " ")
                    (string/replace #" {2,}" " ")
                    string/trim)]
    (if (string/blank? cleaned) "-" cleaned)))

(defn- pair-target
  [pair path-placeholder show-private?]
  (let [w (:witness pair)
        private-redacted? (and (not show-private?)
                               (or (true? (:redacted pair))
                                   (true? (:redacted w))
                                   (privacy/private-witness? pair)
                                   (privacy/private-witness? w)))
        primary-target (or (:path pair)
                           (:path w)
                           (:presentation_url w))
        fallback-target (or (:url w) (:repo w))]
    (cond
      (some? primary-target) (single-line-cell primary-target)
      (some? fallback-target) (if private-redacted?
                                path-placeholder
                                (single-line-cell fallback-target))
      :else "-")))

(defn- pair-quote-preview
  [pair excerpt-placeholder]
  (let [span (:span pair)
        raw-quote (cond
                    (some? (:exact span)) (:exact span)
                    (some? (:start span)) (let [st (:start span)
                                                en (:end span)]
                                            (cond
                                              (and (= st excerpt-placeholder)
                                                   (= en excerpt-placeholder))
                                              excerpt-placeholder

                                              (some? en) (str st " .. " en)
                                              :else st))
                    :else nil)
        cleaned (when (some? raw-quote)
                  (-> (str raw-quote)
                      (string/replace #"[\r\n\t]+" " ")
                      (string/replace #" {2,}" " ")
                      string/trim))]
    (if (string/blank? cleaned)
      "-"
      (utf8/surrogate-safe-preview cleaned pair-quote-preview-max-chars))))

(defn- pad-right
  [s width]
  (let [pad (- (int width) (count s))]
    (if (pos? pad)
      (str s (apply str (repeat pad \space)))
      s)))

(defn- format-table-row
  [cells widths]
  (let [last-idx (dec (count cells))]
    (string/join
     "  "
     (map-indexed (fn [idx cell]
                    (if (= idx last-idx)
                      cell
                      (pad-right cell (nth widths idx))))
                  cells))))

(defn- format-aligned-table
  [headers rows]
  (let [all-rows (cons headers rows)
        col-count (count headers)
        widths (mapv (fn [idx]
                       (apply max (map #(count (nth % idx)) all-rows)))
                     (range col-count))
        sep-row (mapv #(apply str (repeat % \-)) widths)]
    (str (format-table-row headers widths) "\n"
         (string/join "  " sep-row) "\n"
         (string/join "" (map #(str (format-table-row % widths) "\n") rows)))))

(defn- human-pairs
  [v show-private?]
  (let [pairs (:pairs v)
        summary (str "pairs: " (count pairs) " claim-source pair(s)\n")]
    (if (empty? pairs)
      summary
      (let [privacy-cfg (defaults/section :privacy)
            path-placeholder (:redacted_path_placeholder privacy-cfg)
            excerpt-placeholder (:redacted_excerpt_placeholder privacy-cfg)
            rows (mapv (fn [pair]
                         (let [p (if show-private?
                                   pair
                                   (privacy/redact-provenance pair {:show-private false}))
                               claim-id (single-line-cell (or (:claim_id p) (:node_id p)))
                               source-id (single-line-cell (:source_id p))
                               mode-val (:mode p)
                               mode-str (single-line-cell (cond
                                                            (keyword? mode-val) (name mode-val)
                                                            (some? mode-val) (str mode-val)
                                                            :else nil))
                               target (pair-target p path-placeholder show-private?)
                               quote-str (pair-quote-preview p excerpt-placeholder)]
                           [claim-id source-id mode-str target quote-str]))
                       pairs)]
        (str summary
             (format-aligned-table ["claim_id" "source_id" "mode" "target" "quote"] rows))))))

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
             (format-json res)
             (human-pairs res show-private?))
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
        :out (if (= :report query-kw)
               (:json v)
               (if (= "json" fmt)
                 (format-json v)
                 (str (json/generate-string v {:pretty true}) "\n")))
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
       :out (format-json schemas)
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
      (result/let-ok [raw (read-yaml-or-json-file (:output-scope-file opts))]
        (schema/validate :citena/OutputScope (schema/decode :citena/OutputScope raw)))

      has-ptr?
      (schema/validate :citena/OutputScope {:kind :json_pointer
                                            :pointer (:scope-pointer opts)})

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
       (medley/assoc-some {:kind :html_element
                           :selector (:html-selector opts)}
                          :exclude (when has-excl? (vec (:exclude opts)))
                          :inherit_exclude (when (false? (:inherit-exclude opts)) false)
                          :occurrence (:container-occurrence opts)))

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
                  "citena pin requires --file <PATH>, --source <ID=DIR> --source-id <ID> --path <RELPATH>, or --url <URL> --out-dir <DIR>")

      has-url?
      (if (string/blank? (:out-dir opts))
        (result/err :cli/missing-out-dir
                    "citena pin --url requires --out-dir <dir>")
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

(defn- format-exclude-counts
  [counts]
  (when (seq counts)
    (string/join ", "
                 (map #(str (:selector %) ":" (:matches %))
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
                     (when-let [ec (format-exclude-counts (:exclude_counts occ))]
                       (str " excludes=" ec))
                     (when-let [isc (format-ignore-span-counts (:ignore_span_counts occ))]
                       (str " ignore_spans=" isc))
                     "\n"
                     (if (:valid occ)
                       (str "    kernel: " (pr-str (:rendered_text occ)) "\n")
                       (str "    error: " (get-in occ [:error :message]) "\n"))))))
        (str header
             "selector: " (get-in insp [:container :selector])
             " (occurrence=" (:occurrence insp) "/" (:match_count insp) ")\n"
             (when-let [ec (format-exclude-counts (:exclude_counts insp))]
               (str "excludes: " ec "\n"))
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
         (when-let [ec (format-exclude-counts (:exclude_counts insp))]
           (str "excludes: " ec "\n"))
         (when-let [isc (format-ignore-span-counts (:ignore_span_counts insp))]
           (str "ignore_spans: " isc "\n"))
         "--- kernel ---\n"
         (:kernel_text insp) "\n"
         "--- citation ---\n"
         yaml-str)))

(defn- read-project-defaults-for-cli
  [opts]
  (let [cfg-path (or (:config opts)
                     (let [candidate (str (bfs/path (or (:project opts) ".") "citena.yaml"))]
                       (when (bfs/exists? candidate) candidate)))]
    (if (nil? cfg-path)
      (result/ok nil)
      (fs/read-yaml-file cfg-path {:key-fn keyword}))))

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
      (result/err :cli/missing-url "capture requires a <url> argument" [:url])
      (result/let-ok [proj-defaults (read-project-defaults-for-cli opts)
                      {:keys [user-routes user-providers user-config-path]}
                      (read-user-routes-and-providers-for-cli opts)
                      cli-cap-pairs (result/collect
                                     (map capture-cmd/parse-cli-capture-cmd-spec
                                          (or (:capture-cmd opts) [])))]
        (capture-cmd/capture-url!
         url
         (:out-dir opts)
         (medley/assoc-some {:capture-cmds (into {} cli-cap-pairs)
                             :env-allowlist (vec (or (:env-allow opts) []))
                             :show-private (boolean (:show-private opts))}
                            :source-id (:source-id opts)
                            :project-defaults proj-defaults
                            :user-routes user-routes
                            :user-providers user-providers
                            :user-config-path user-config-path))))))

(defn- human-capture-result
  [cap yaml-str]
  (str "source_id: " (:source_id cap) "\n"
       "path: " (:path cap) "\n"
       "out_dir: " (:out_dir cap) "\n"
       "provider: " (get-in cap [:route :provider]) "\n"
       "presentation_url: " (get-in cap [:route :presentation_url]) "\n"
       "snapshot_sha256: " (:snapshot_sha256 cap) "\n"
       "--- source_entry ---\n"
       yaml-str))

(defn- handle-capture
  [opts fmt]
  (result->cli-response
   fmt
   (result/let-ok [cap (run-capture-for-cli opts)]
     (let [public-cap (dissoc cap :bytes)]
       (if (= "json" fmt)
         (result/ok (format-json public-cap))
         (result/map-ok (yaml/emit-string (:source_entry public-cap))
                        #(if (= "human" fmt) (human-capture-result public-cap %) %)))))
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
                     "json" (result/ok (format-json (medley/assoc-some insp-val :capture capture)))
                     "human" (result/ok (human-pin-inspect insp-val))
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
                     (result/ok (format-json (medley/assoc-some pin-val :capture capture)))
                     (result/map-ok (yaml/emit-string (:citation pin-val))
                                    #(if (= "human" fmt) (human-pin-result pin-val %) %)))))))))
       (fn [out-str]
         {:exit exit-ok :out out-str :err ""})
       pin-error-response))))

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
             (format-json report)
             (human-snapshot-check report))
      :err ""})
   snapshot-error-response))

(defn- human-route
  [m]
  (str "route: " (:route_id m) " (layer=" (name (:layer m)) ")\n"
       "provider: " (:provider m)
       (when-let [wk (:witness_kind m)] (str " (witness_kind=" (name wk) ")")) "\n"
       "presentation_url: " (:presentation_url m) "\n"
       (when (true? (:redacted m))
         "redacted: true\n")
       (when (seq (:params m))
         (str "params:\n"
              (string/join "" (for [[k v] (sort-by key (:params m))]
                                (str "  " k ": " v "\n")))))
       (when (seq (:target m))
         (str "target:\n"
              (string/join "" (for [[k v] (sort-by key (:target m))]
                                (str "  " k ": " v "\n")))))))

(defn- read-project-routes-for-cli
  [opts]
  (let [cfg-path (or (:config opts)
                     (let [candidate (str (bfs/path (or (:project opts) ".") "citena.yaml"))]
                       (when (bfs/exists? candidate) candidate)))]
    (if (nil? cfg-path)
      (result/ok nil)
      (result/bind (fs/read-yaml-file cfg-path {:key-fn keyword})
                   (fn [raw-cfg]
                     (result/map-ok (defaults/validate-override raw-cfg) :routes))))))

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
                 (format-json matched)
                 (human-route matched))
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
           {:strict {:coerce :boolean :desc "Escalate context-drift, watch gaps, unused witnesses, and inconclusive rows to exit 1"}
            :no-drift {:coerce :boolean :desc "Skip citation drift evaluation against source checkouts (alias for --graph-only)"}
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
    ["capture"]
    "Out-of-band route and fetch a URL via an allowlisted capture plugin"
    {:url {:ref "<url>" :coerce :string :desc "URL to route and capture"}
     :out-dir (non-blank-required-spec "<dir>"
                                       "Target directory for vendored canonical snapshot"
                                       "capture requires --out-dir <dir>")
     :source-id {:ref "<id>" :coerce :string :desc "Optional source ID for capture metadata"}
     :capture-cmd {:ref "<PROV=CMD>" :coerce [:string] :desc "Allowlisted out-of-band capture plugin command (repeatable)"}
     :env-allow {:ref "<VAR>" :coerce [:string] :desc "Additional allowlisted env/secret variable name (repeatable)"}
     :project {:ref "<dir>" :desc "Project directory (default .)"}
     :config {:ref "<file>" :desc "Override citena.yaml configuration path"}
     :user-config {:ref "<file>" :desc "Override user config.yaml path (default $XDG_CONFIG_HOME/citena/config.yaml)"}
     :show-private {:coerce :boolean :desc "Disable private route redaction"}
     :format (format-option-spec #{"human" "json" "yaml"} "yaml" "<yaml|json|human>")}
    handle-capture
    :args->opts [:url])
   (command-entry
    ["pin"]
    "Inspect minimal kernels and emit verified YAML 1.2 or JSON citation snippets"
    pin-spec
    handle-pin
    :err-resp-fn pin-error-response)
   (command-entry
    ["route"]
    "Resolve a URL to a canonical provider and target template offline"
    {:url {:ref "<url>" :coerce :string :desc "URL to route offline"}
     :project {:ref "<dir>" :desc "Project directory (default .)"}
     :config {:ref "<file>" :desc "Override citena.yaml configuration path"}
     :user-config {:ref "<file>" :desc "Override user config.yaml path (default $XDG_CONFIG_HOME/citena/config.yaml)"}
     :show-private {:coerce :boolean :desc "Disable private route host/path redaction"}
     :format default-format-opt}
    handle-route
    :args->opts [:url])
   {:cmds ["snapshot"]
    :doc "Evaluate offline candidate snapshots against scoped source kernels"}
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
            :kernel-only {:coerce :boolean :desc "Gate updates strictly on Level 2/3 kernel changes (ignore outer-churn-only)"}})
    handle-snapshot-check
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
  {[["capture"] :out-dir]
   [:cli/missing-out-dir "capture requires --out-dir <dir>"]
   [["schema" "bundle"] :input]
   [:cli/missing-input "schema bundle requires --input <consumer-schema.json>"]
   [["snapshot" "check"] :source-id]
   [:cli/missing-source-id "snapshot check requires --source-id <ID>"]
   [["snapshot" "check"] :candidate]
   [:cli/missing-candidate "snapshot check requires --candidate <file>"]})

(defn- valid-error-format
  [opts dispatch]
  (let [fmt (:format opts)
        allowed (if (contains? #{["pin"] ["capture"]} dispatch)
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
                    ["snapshot"] (str "Expected 'citena snapshot check', got: "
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
