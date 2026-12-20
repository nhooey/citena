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
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.shell.synth-cmd :as synth-cmd]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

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
   :format (format-option-spec #{"human" "json" "yaml"} "yaml" "<yaml|json|human>")})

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
  [opts fmt]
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
                                (medley/assoc-some
                                 :full-audit (when (:full-audit opts) true)
                                 :as-of (:as-of opts)
                                 :target-release (:target-release opts))))]
        (if (result/err? res)
          (error-response fmt (:errors res))
          (let [v (:value res)]
            {:exit (:exit_code v)
             :out (if (= "json" fmt) (format-json v) (human-verify v show-suppressed?))
             :err ""}))))))

(defn- handle-build
  [opts fmt]
  (let [loaded-res (load-project-and-sources opts false)]
    (if (result/err? loaded-res)
      (error-response fmt (:errors loaded-res))
      (let [{:keys [raw-project source-store]} (:value loaded-res)
            build-res (api/build raw-project
                                 (-> {:source-store source-store
                                      :require-synth? true}
                                     (assoc-cli-show-private opts)
                                     (medley/assoc-some
                                      :strict? (when (contains? opts :strict) (boolean (:strict opts)))
                                      :as-of (:as-of opts)
                                      :target-release (:target-release opts))))]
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
                            (if (:up-to-date? chk) "build --check: OK\n" "build --check: OUT OF DATE\n"))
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
                     :err ""}))))))))))

(defn- handle-drift
  [opts fmt]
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
                               (medley/assoc-some :full-audit (when (:full-audit opts) true))))]
        (if (result/err? res)
          (error-response fmt (:errors res))
          (let [report (:value res)
                failed? (or (pos? (get-in report [:summary :failed] 0))
                            (and (:strict report)
                                 (pos? (get-in report [:summary :watch_gaps] 0))))]
            {:exit (if failed? exit-check-failed exit-ok)
             :out (if (= "json" fmt) (format-json report) (human-drift report show-suppressed?))
             :err ""}))))))

(defn- handle-recover
  [opts fmt]
  (let [loaded-res (load-project-and-sources opts false)]
    (if (result/err? loaded-res)
      (error-response fmt (:errors loaded-res))
      (let [{:keys [raw-project source-store]} (:value loaded-res)
            res (api/recover raw-project
                             (assoc-cli-show-private {:source-store source-store} opts))]
        (if (result/err? res)
          (error-response fmt (:errors res))
          (let [v (:value res)]
            {:exit exit-ok
             :out (if (= "json" fmt) (format-json v) (human-recover v))
             :err ""}))))))

(defn- handle-synth
  [cmd-argv opts fmt]
  (if (and (:check opts) (:write opts))
    (error-response fmt [(result/error :cli/conflicting-flags
                                       "Specify either --check or --write, not both")])
    (let [loaded-res (load-project-and-sources opts false)]
      (if (result/err? loaded-res)
        (error-response fmt (:errors loaded-res))
        (let [{:keys [raw-project source-store]} (:value loaded-res)
              common-opts (assoc-cli-show-private {:source-store source-store
                                                   :node-ids (:node opts)}
                                                  opts)]
          (if (:write opts)
            (let [argv (or cmd-argv (synth-cmd/load-user-synth-cmd))
                  argv-res (synth-cmd/validate-argv argv)]
              (if (result/err? argv-res)
                (error-response fmt (:errors argv-res))
                (let [cfg-res (defaults/resolve-config (:defaults raw-project))
                      synth-cfg (when (result/ok? cfg-res) (:synthesis (:value cfg-res)))
                      runner (synth-cmd/make-runner
                              (:value argv-res)
                              (medley/assoc-some {}
                                                 :timeout-seconds (:timeout_seconds synth-cfg)
                                                 :max-stdout-bytes (:max_stdout_bytes synth-cfg)))
                      lock-res (api/synth-lock raw-project
                                               (assoc common-opts
                                                      :synthesizer runner
                                                      :force? (boolean (:force opts))))]
                  (if (result/err? lock-res)
                    (error-response fmt (:errors lock-res))
                    (let [lock-p (bfs/path (:lock-path raw-project))
                          parent-dir (or (some-> (bfs/parent lock-p) str) ".")
                          filename (bfs/file-name lock-p)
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
                   :err ""})))))))))

(defn- handle-pairs
  [opts fmt]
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
             :err ""}))))))

(defn- handle-provenance
  [opts fmt]
  (let [loaded-res (load-project-and-sources opts false)]
    (if (result/err? loaded-res)
      (error-response fmt (:errors loaded-res))
      (let [query-kw (keyword (:query opts))
            res (api/provenance (:raw-project (:value loaded-res))
                                (-> {:query query-kw}
                                    (assoc-cli-show-private opts)
                                    (medley/assoc-some :target (:target opts))))]
        (if (result/err? res)
          (error-response fmt (:errors res))
          (let [v (:value res)]
            {:exit exit-ok
             :out (if (= :report query-kw)
                    (:json v)
                    (if (= "json" fmt)
                      (format-json v)
                      (str (json/generate-string v {:pretty true}) "\n")))
             :err ""}))))))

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
      (let [write-res (fs/write-outputs-atomically! out-dir schemas)]
        (if (result/err? write-res)
          (error-response "human" (:errors write-res))
          {:exit exit-ok
           :out (str "Exported " (count schemas) " schemas to " (:out-dir (:value write-res)) "\n")
           :err ""}))
      {:exit exit-ok
       :out (format-json schemas)
       :err ""})))

(defn- handle-schema-bundle
  [opts fmt]
  (if (and (:check opts) (string/blank? (:out opts)))
    (error-response fmt [(result/error :cli/missing-out
                                       "schema bundle --check requires --out <bundled.json>")])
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
                 :err ""}))))))))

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
  [opts fmt]
  (if (and (:list-containers opts) (:preview opts))
    (error-response fmt [(result/error :cli/conflicting-flags
                                       "Specify either --list-containers or --preview, not both")])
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
                      policy-opts (medley/assoc-some {}
                                                     :sources-catalog sources-catalog
                                                     :source-id source-id
                                                     :base-profiles base-profiles
                                                     :max-ignore-span-chars max-ignore-span-chars)]
                  (if inspect-only?
                    (let [insp-opts (merge policy-opts
                                           (medley/assoc-some
                                            {:list-containers? (boolean (:list-containers opts))
                                             :preview? (boolean (:preview opts))}
                                            :output_scope output-scope
                                            :container container
                                            :match_mode (some-> (:match-mode opts) keyword)))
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
                          pin-spec (medley/assoc-some {:source_id source-id
                                                       :mode (keyword (:mode opts))
                                                       :auto-borders (boolean (:auto-borders opts))}
                                                      :path path
                                                      :output_scope output-scope
                                                      :container container
                                                      :span span)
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
                                 :err ""}))))))))))))))))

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
                                       (medley/assoc-some :path (:value path-res))))]
                    (if (result/err? check-res)
                      (snapshot-error-response fmt (:errors check-res))
                      (let [report (:value check-res)]
                        {:exit (if (:should_update report) exit-check-failed exit-ok)
                         :out (if (= "json" fmt)
                                (format-json report)
                                (human-snapshot-check report))
                         :err ""}))))))))))))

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
  [cmds doc spec handler-fn & {:keys [err-resp-fn epilog]}]
  (let [order (conj (vec (sort-by name (keys spec))) :help)]
    (medley/assoc-some
     {:cmds cmds
      :doc doc
      :spec spec
      :order order
      :restrict true
      :fn (wrap-command handler-fn (or err-resp-fn error-response))}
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
    ["pin"]
    "Inspect minimal kernels and emit verified YAML 1.2 or JSON citation snippets"
    pin-spec
    handle-pin
    :err-resp-fn pin-error-response)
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
  {[["schema" "bundle"] :input]
   [:cli/missing-input "schema bundle requires --input <consumer-schema.json>"]
   [["snapshot" "check"] :source-id]
   [:cli/missing-source-id "snapshot check requires --source-id <ID>"]
   [["snapshot" "check"] :candidate]
   [:cli/missing-candidate "snapshot check requires --candidate <file>"]})

(defn- valid-error-format
  [opts dispatch]
  (let [fmt (:format opts)
        allowed (if (= ["pin"] dispatch)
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
  (let [v-args (vec args)
        [dispatch-args synth-cmd-argv]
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
                   :error-fn handle-dispatch-error})))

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
