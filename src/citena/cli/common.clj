(ns citena.cli.common
  "Shared CLI option specifications, exit-code mapping, project/config loading,
  and parser-worker lifecycle helpers backing `citena.cli`."
  (:require
   [babashka.fs :as bfs]
   [citena.cli.format :as cli-fmt]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.shell.fs :as fs]
   [citena.shell.parser-worker :as parser-worker]
   [citena.shell.proc :as proc]
   [clojure.string :as string]
   [medley.core :as medley]))

(def exit-ok 0)
(def exit-check-failed 1)
(def exit-usage-or-io 2)

(defn- corrupt-synth-lock-error?
  [err]
  (let [path (:path err)
        code (:code err)]
    (and (= :synth-lock (first path))
         (or (= :schema/invalid code)
             (= "yaml" (when (keyword? code) (namespace code)))))))

(defn exit-code-for-error
  "Maps a structured `citena.result` error map to CLI exit code `1` (graph,
  policy gate, or corrupt `synth.lock.yaml`) or `2` (usage, schema, I/O, or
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

(defn error-response
  [fmt errors]
  (merge {:exit (exit-code-for-errors errors)}
         (cli-fmt/format-error-output fmt errors)))

(defn result->cli-response
  ([fmt res ok-fn]
   (result->cli-response fmt res ok-fn error-response))
  ([fmt res ok-fn err-resp-fn]
   (if (result/err? res)
     (err-resp-fn fmt (:errors res))
     (ok-fn (:value res)))))

(defn read-yaml-or-json-file
  [path]
  (let [lower (string/lower-case path)]
    (if (or (string/ends-with? lower ".yaml")
            (string/ends-with? lower ".yml"))
      (fs/read-yaml-file path)
      (fs/read-json-file path))))

(defn check-or-write-outputs
  [opts fmt out-dir files {:keys [check-ok check-fail write-human-fn]}]
  (if (:check opts)
    (result->cli-response
     fmt
     (fs/check-outputs out-dir files)
     (fn [chk]
       {:exit (if (:up-to-date? chk) exit-ok exit-check-failed)
        :out (cli-fmt/render-formatted fmt chk #(if (:up-to-date? chk) check-ok check-fail))
        :err ""}))
    (result->cli-response
     fmt
     (fs/write-outputs-atomically! out-dir files)
     (fn [wr]
       {:exit exit-ok
        :out (cli-fmt/render-formatted fmt wr #(write-human-fn wr))
        :err ""}))))

(defn split-output-file-target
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

(defn- format-expected-label
  [allowed-formats]
  (let [ordered (vec (sort allowed-formats))]
    (case (count ordered)
      1 (first ordered)
      2 (str (first ordered) " or " (second ordered))
      (str (string/join ", " (pop ordered)) ", or " (peek ordered)))))

(defn format-option-spec
  [allowed-formats default-fmt ref]
  (let [expected (format-expected-label allowed-formats)]
    {:ref ref
     :coerce :string
     :default default-fmt
     :desc "Output format"
     :validate {:pred allowed-formats
                :ex-msg (fn [{:keys [value]}]
                          (str "Invalid --format value (expected " expected "): " value))}}))

(def default-format-opt
  (format-option-spec #{"human" "json" "yaml"} "human" "<human|json|yaml>"))

(def yaml-format-opt
  (format-option-spec #{"human" "json" "yaml"} "yaml" "<yaml|json|human>"))

(def project-config-spec
  {:project {:ref "<dir>" :coerce :string :desc "Project directory (default ./citena/ or .)"}
   :config {:ref "<file>" :coerce :string :desc "Override citena.yaml configuration path"}})

(def user-config-spec
  {:user-config {:ref "<file>" :coerce :string :desc "Override user config.yaml path (default $XDG_CONFIG_HOME/citena/config.yaml)"}})

(def privacy-spec
  {:show-private {:coerce :boolean :desc "Disable private witness or route redaction"}})

(def source-mount-spec
  {:source {:ref "<ID=PATH>" :coerce [:string] :desc "Read-only source directory mapping (repeatable)"}
   :allow-store-root {:ref "<path>" :coerce [:string] :desc "Declared read-only /nix/store symlink root (repeatable)"}
   :parser-worker {:ref "<FMT=CMD>" :coerce [:string] :desc "External NDJSON parser worker command (repeatable)"}})

(def capture-plugin-spec
  {:capture-cmd {:ref "<PROV=CMD>" :coerce [:string] :desc "Allowlisted out-of-band capture plugin command (repeatable)"}
   :env-allow {:ref "<VAR>" :coerce [:string] :desc "Additional allowlisted env/secret variable name (repeatable)"}
   :store {:ref "<NS=SPEC>" :coerce [:string] :desc "Prepend store/locator spec for namespace (repeatable)"}
   :git-store {:ref "<SPEC>" :coerce [:string] :desc "Shorthand for --store git=<SPEC> (repeatable)"}})

(defn parse-cli-stores
  "Parses repeatable `--store <ns>=<spec>` and `--git-store <spec>` CLI flags
  into a `{ns-str [specs...]}` map wrapped in a `citena.result` envelope."
  [opts]
  (let [git-specs (keep #(when (and (string? %) (not (string/blank? %))) ["git" (string/trim %)])
                        (or (:git-store opts) []))]
    (result/map-ok
     (result/collect (map defaults/parse-cli-store-spec (or (:store opts) [])))
     (fn [parsed-pairs]
       (reduce (fn [acc [ns-str spec]]
                 (update acc ns-str (fnil conj []) spec))
               {}
               (concat parsed-pairs git-specs))))))

(def project-base-spec
  (merge project-config-spec
         source-mount-spec
         privacy-spec
         {:document {:ref "<file>" :desc "Override Hybrid B or IR document path"}
          :sources {:ref "<file>" :desc "Override sources.yaml path"}
          :citations {:ref "<file>" :desc "Override citations.yaml path"}
          :frontend {:ref "<id>" :coerce :string :desc "Authoring frontend ID (yaml-tree|manifests)"}
          :format default-format-opt}))

(def common-spec
  (merge project-base-spec
         {:ledger {:ref "<file>" :coerce [] :desc "Observation ledger path (repeatable)"}
          :lock {:ref "<file>" :desc "Override synth.lock.yaml path"}
          :watch {:ref "<file>" :desc "Override watch.yaml path"}}))

(def ledger-eval-spec
  {:as-of {:ref "<ISO>" :desc "Deterministic ISO-8601 instant for ledger expiration checks"}
   :target-release {:ref "<ver>" :desc "Target release version for release_range checks"}})

(def drift-audit-spec
  {:strict {:coerce :boolean :desc "Escalate context_drift and watch gaps to exit 1 (defaults to drift.strict in defaults.yaml; pass --no-strict to disable)"}
   :full-audit {:coerce :boolean :desc "Disable layered short-circuiting and recompute all Level 1-3 hashes"}
   :show-suppressed {:coerce :boolean :desc "Display suppressed outer-churn items in human output"}
   :no-suppress {:coerce :boolean :desc "Disable outer_churn: suppress globally and evaluate raw ambient_update"}})

(defn non-blank-required-spec
  [ref desc missing-msg]
  {:ref ref
   :coerce :string
   :require true
   :desc desc
   :validate {:pred (complement string/blank?)
              :ex-msg (constantly missing-msg)}})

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

(defn resolve-cli-strict
  "Resolves effective `strict` flag from CLI `--strict`/`--no-strict`, project
  `citena.yaml`, or shipped `resources/citena/defaults.yaml` (`drift.strict`)."
  [opts raw-project]
  (resolve-cli-drift-flag opts raw-project :strict :strict
                          (:strict (defaults/section :drift))))

(defn resolve-cli-show-suppressed
  [opts raw-project]
  (resolve-cli-drift-flag opts raw-project :show-suppressed :show_suppressed
                          (:show_suppressed (defaults/section :drift))))

(defn resolve-cli-show-private
  [opts raw-project]
  (cond
    (contains? opts :show-private) (boolean (:show-private opts))
    (some? (get-in raw-project [:defaults :privacy :show_private]))
    (boolean (get-in raw-project [:defaults :privacy :show_private]))
    (some? (get-in raw-project [:defaults "privacy" "show_private"]))
    (boolean (get-in raw-project [:defaults "privacy" "show_private"]))
    :else (boolean (:show_private (defaults/section :privacy)))))

(defn assoc-cli-show-private
  [api-opts cli-opts]
  (if (contains? cli-opts :show-private)
    (assoc api-opts :show-private (boolean (:show-private cli-opts)))
    api-opts))

(defn with-cli-parsers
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

(defn load-project-for-cli
  "Routes CLI project, source-mount, and snapshot loading exclusively through
  `citena.shell.fs/load-project-dir` so `:sources-map` and `watch.yaml`
  inventory on `citena/snapshots/` match library calls identically."
  [working-dir opts need-inventory?]
  (fs/load-project-dir
   (:project opts)
   (medley/assoc-some {:base-dir working-dir
                       :config (:config opts)
                       :sources (:sources opts)
                       :citations (:citations opts)
                       :document (:document opts)
                       :ledgers (:ledger opts)
                       :lock (:lock opts)
                       :watch (:watch opts)
                       :source (:source opts)
                       :allow-store-root (:allow-store-root opts)
                       :include-inventory? (boolean need-inventory?)}
                      :frontend (some-> (:frontend opts) keyword)
                      :as-of (:as-of opts)
                      :strict? (when (contains? opts :strict)
                                 (boolean (:strict opts))))))

(defn read-project-defaults-for-cli
  [working-dir opts]
  (if-let [cfg-path (:config opts)]
    (fs/read-yaml-file cfg-path {:key-fn keyword})
    (result/bind
     (fs/discover-project-dir (:project opts) {:base-dir working-dir :required? false})
     (fn [dir]
       (let [candidate (str (bfs/path dir "citena.yaml"))]
         (if (bfs/exists? candidate)
           (fs/read-yaml-file candidate {:key-fn keyword})
           (result/ok nil)))))))

(defn read-user-routes-and-providers-for-cli
  [opts]
  (if-let [ucfg-path (:user-config opts)]
    (result/map-ok (fs/read-yaml-file ucfg-path {:key-fn keyword})
                   (fn [cfg]
                     {:user-routes (:routes cfg)
                      :user-providers (:providers cfg)
                      :user-stores (:stores cfg)
                      :user-config-path ucfg-path}))
    (let [cfg (proc/load-user-config)]
      (result/ok {:user-routes (:routes cfg)
                  :user-providers (:providers cfg)
                  :user-stores (:stores cfg)}))))

(defn read-project-routes-for-cli
  [working-dir opts]
  (result/bind
   (if-let [cfg-path (:config opts)]
     (result/ok cfg-path)
     (result/map-ok
      (fs/discover-project-dir (:project opts) {:base-dir working-dir :required? false})
      (fn [dir]
        (let [candidate (str (bfs/path dir "citena.yaml"))]
          (when (bfs/exists? candidate) candidate)))))
   (fn [cfg-path]
     (if (nil? cfg-path)
       (result/ok nil)
       (result/bind (fs/read-yaml-file cfg-path {:key-fn keyword})
                    (fn [raw-cfg]
                      (result/map-ok (defaults/validate-override raw-cfg) :routes)))))))

(defn read-user-routes-for-cli
  [opts]
  (if-let [ucfg-path (:user-config opts)]
    (result/map-ok (fs/read-yaml-file ucfg-path {:key-fn keyword}) :routes)
    (result/ok (:routes (proc/load-user-config)))))
