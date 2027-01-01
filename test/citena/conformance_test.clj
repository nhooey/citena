(ns citena.conformance-test
  "Language-agnostic conformance suite runner discovering every standalone
  fixture directory under `spec/fixtures/`.

  Runs every fixture in-process against `citena.api` during `clojure -M:test`
  and runs every CLI-compatible fixture against an explicit `--bin <path>`
  argument when invoked via
  `clojure -Sdeps '{:paths [\"src\" \"resources\" \"test\"]}' -M -m citena.conformance-test`."
  (:require
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.cli :as cli]
   [citena.emit.citations-md :as emit-citations]
   [citena.emit.html :as emit-html]
   [citena.hash :as hash]
   [citena.markdown.commonmark :as cm]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.fs :as fs]
   [citena.shell.http-server :as http-server]
   [citena.shell.sources :as sources]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.io BufferedReader ByteArrayOutputStream File InputStreamReader)
   (java.net URI)
   (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse HttpResponse$BodyHandlers)
   (java.nio.charset StandardCharsets)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.time Duration)
   (java.util List)
   (java.util.concurrent TimeUnit)))

(def ^:private default-fixtures-dir "spec/fixtures")

(defn- discover-fixture-dirs
  [fixtures-dir]
  (let [root (io/file fixtures-dir)]
    (->> (file-seq root)
         (filter #(= "case.yaml" (.getName ^File %)))
         (map #(.getParentFile ^File %))
         (sort-by #(.getPath ^File %))
         vec)))

(defn- read-case
  [^File dir]
  (let [case-file (io/file dir "case.yaml")
        parsed (yaml/parse-string (slurp case-file :encoding "UTF-8") {:key-fn keyword})]
    (when (result/err? parsed)
      (throw (ex-info (str "Failed parsing " (.getPath case-file))
                      {:errors (:errors parsed)})))
    (:value parsed)))

(def ^:private mock-leaf-handlers
  {:linter_rule
   {:schema [:map {:closed true}
             [:rule_name [:string {:min 1}]]
             [:omit :boolean]
             [:agent_reason {:optional true} [:string {:min 1}]]]
    :render-markdown (fn [node _ctx]
                       (when-not (:omit node)
                         (str "- **`" (:rule_name node) "`**: "
                              (or (:agent_reason node) "Enabled."))))}})

(defn- mock-classifier
  [node {:keys [tier]}]
  (when (and (= "low" tier)
             (some #{"tier-high"} (:tags node)))
    {:disposition :omitted
     :reason {:audience :maintainer
              :text "Pruned for low-tier profile."}}))

(defn- extension-opts
  [ext-name]
  (case ext-name
    "mock-client"
    {:leaf-handlers mock-leaf-handlers
     :primary-output {:path "SKILL.md"
                      :transform (fn [md _ctx]
                                   (str "---\nname: conformance-skill\n---\n\n" md))}}

    "mock-client-low"
    {:leaf-handlers mock-leaf-handlers
     :node-classifier mock-classifier
     :ctx {:tier "low"}
     :primary-output {:path "SKILL.md"
                      :transform (fn [md _ctx]
                                   (str "---\nname: conformance-skill\n---\n\n" md))}}

    {}))

(defn- fixture-source-specs
  [^File dir case-spec]
  (cond
    (seq (:sources_mounts case-spec))
    (mapv (fn [{:keys [source_id sources_dir]}]
            (str source_id "=" (.getPath (io/file dir sources_dir))))
          (:sources_mounts case-spec))

    (and (:sources_dir case-spec) (:source_id case-spec))
    [(str (:source_id case-spec) "=" (.getPath (io/file dir (:sources_dir case-spec))))]

    :else []))

(defn- load-fixture-inputs
  [^File dir case-spec]
  (if (:auto_discover case-spec)
    (let [loaded-res (fs/load-project-dir nil {:base-dir (.getPath dir) :include-inventory? true})
          _ (when (result/err? loaded-res)
              (throw (ex-info (str "Failed auto-discovering fixture " (.getPath dir))
                              {:errors (:errors loaded-res)})))
          {:keys [project raw-project source-store source-inventory]} (:value loaded-res)]
      {:raw-project project
       :raw-project-map raw-project
       :sources-dir nil
       :source-store source-store
       :source-inventory source-inventory})
    (let [proj-res (fs/read-project-dir (.getPath dir) {})
          _ (when (result/err? proj-res)
              (throw (ex-info (str "Failed reading fixture " (.getPath dir))
                              {:errors (:errors proj-res)})))
          sources-dir (when-let [rel (:sources_dir case-spec)]
                        (.getPath (io/file dir rel)))
          mount-specs (fixture-source-specs dir case-spec)
          store-res (if (seq mount-specs)
                      (sources/open-source-store mount-specs
                                                 {:include-inventory? true})
                      (result/ok {:source-store nil :inventory {}}))
          _ (when (result/err? store-res)
              (throw (ex-info (str "Failed opening fixture sources " (.getPath dir))
                              {:errors (:errors store-res)})))]
      {:raw-project (:value proj-res)
       :sources-dir sources-dir
       :source-store (:source-store (:value store-res))
       :source-inventory (:inventory (:value store-res))})))

(defn- materialize-source-bytes
  [^File source-file case-spec]
  (let [raw (Files/readAllBytes (.toPath source-file))]
    (if (= "crlf" (:line_endings case-spec))
      (-> (String. raw StandardCharsets/UTF_8)
          (string/replace "\r\n" "\n")
          (string/replace "\r" "\n")
          (string/replace "\n" "\r\n")
          (.getBytes StandardCharsets/UTF_8))
      raw)))

(defn- markdown-container-rows
  [^File source-file case-spec]
  (let [parser (cm/parser)
        raw (materialize-source-bytes source-file case-spec)
        res (cm/parse-containers parser raw)]
    (assert (result/ok? res) (str "Failed parsing " (.getPath source-file)))
    (mapv (fn [c]
            (string/join "\t"
                         [(name (:kind c))
                          (string/join "/" (:heading-path c))
                          (or (:index c) "")
                          (or (:lang c) "")
                          (:byte-start c)
                          (:byte-end c)
                          (hash/sha256-bytes (:raw-bytes c))
                          (hash/container-norm-sha256 (:kind c) (:text c))
                          (hash/sha256-string (:rendered-text c))]))
          (:value res))))

(defn- check-verify-result
  [label case-spec res]
  (if (result/err? res)
    (do
      (is (= 1 (:expected_exit case-spec)) (str label " unexpected error: " (pr-str (:errors res))))
      (when-let [code (:expected_error_code case-spec)]
        (is (some #(= code (name (:code %))) (:errors res))
            (str label " expected error code " code ", got " (pr-str (:errors res))))))
    (let [v (:value res)]
      (is (= (:expected_exit case-spec) (:exit_code v)) (str label " exit_code"))
      (when-let [st (:expected_drift_status case-spec)]
        (is (= (keyword st) (get-in v [:drift :results 0 :status])) (str label " drift status")))
      (when-let [rsn (:expected_reason case-spec)]
        (is (= (keyword rsn) (get-in v [:drift :results 0 :reason])) (str label " drift reason")))
      (when (contains? case-spec :expected_rewrap_only)
        (is (= (:expected_rewrap_only case-spec) (get-in v [:drift :results 0 :rewrap_only]))
            (str label " rewrap_only")))
      (when (contains? case-spec :expected_rejected_alerts)
        (is (= (:expected_rejected_alerts case-spec) (get-in v [:drift :summary :rejected_alerts]))
            (str label " rejected_alerts")))
      (when (contains? case-spec :expected_watch_gaps)
        (is (= (:expected_watch_gaps case-spec) (get-in v [:drift :summary :watch_gaps]))
            (str label " watch_gaps")))
      (when (contains? case-spec :expected_unanchored_count)
        (is (= (:expected_unanchored_count case-spec) (get-in v [:drift :summary :unanchored]))
            (str label " unanchored count")))
      (when (contains? case-spec :expected_suppressed_outer_churn)
        (is (= (:expected_suppressed_outer_churn case-spec)
               (get-in v [:drift :summary :suppressed_outer_churn]))
            (str label " suppressed_outer_churn")))
      (when-let [exp-stats (:expected_stats case-spec)]
        (is (= exp-stats (get-in v [:drift :stats]))
            (str label " drift stats")))
      (when-let [exp-results (:expected_results case-spec)]
        (is (= (count exp-results) (count (get-in v [:drift :results])))
            (str label " drift result count"))
        (doseq [[idx exp] (map-indexed vector exp-results)]
          (let [actual (get-in v [:drift :results idx])]
            (when-let [st (:status exp)]
              (is (= (keyword st) (:status actual)) (str label " result[" idx "] status")))
            (when-let [rsn (:reason exp)]
              (is (= (keyword rsn) (:reason actual)) (str label " result[" idx "] reason")))
            (when-let [et (:evaluated_to exp)]
              (is (= (keyword et) (:evaluated_to actual)) (str label " result[" idx "] evaluated_to")))
            (when (contains? exp :short_circuited)
              (is (= (:short_circuited exp) (:short_circuited actual))
                  (str label " result[" idx "] short_circuited")))
            (when (contains? exp :outer_churn_suppressed)
              (is (= (:outer_churn_suppressed exp) (:outer_churn_suppressed actual))
                  (str label " result[" idx "] outer_churn_suppressed")))
            (when (contains? exp :failed)
              (is (= (:failed exp) (:failed actual)) (str label " result[" idx "] failed"))))))
      (when (contains? case-spec :expected_ledger_expired)
        (is (= (:expected_ledger_expired case-spec) (get-in v [:ledgers 0 :summary :expired]))
            (str label " ledger expired")))
      (when (contains? case-spec :expected_ledger_changed)
        (is (= (:expected_ledger_changed case-spec) (get-in v [:ledgers 0 :summary :changed]))
            (str label " ledger changed")))
      (when-let [exp-codes (:expected_policy_finding_codes case-spec)]
        (is (= (vec exp-codes)
               (mapv #(let [c (:code %)]
                        (if (keyword? c) (str (namespace c) "/" (name c)) (str c)))
                     (:policy_findings v)))
            (str label " policy_findings codes"))))))

(defn- run-in-process-fixture!
  [^File dir]
  (let [label (.getPath dir)
        case-spec (read-case dir)]
    (testing label
      (case (:kind case-spec)
        "markdown"
        (let [expected (->> (slurp (io/file dir "containers.expected.tsv") :encoding "UTF-8")
                            string/split-lines
                            (remove string/blank?)
                            vec)
              actual (markdown-container-rows (io/file dir "source.md") case-spec)]
          (is (= expected actual) (str label " markdown container parity mismatch")))

        "verify"
        (let [{:keys [raw-project source-store source-inventory]} (load-fixture-inputs dir case-spec)
              base-opts (cond-> {:strict? (boolean (:strict case-spec))
                                 :skip-drift? (boolean (:graph_only case-spec))
                                 :show-private (boolean (:show_private case-spec))
                                 :source-store source-store
                                 :source-inventory source-inventory}
                          (:full_audit case-spec) (assoc :full-audit true)
                          (some? (:as_of case-spec)) (assoc :as-of (:as_of case-spec)))
              res (api/verify raw-project base-opts)]
          (check-verify-result label case-spec res)
          (when (contains? case-spec :strict_expected_exit)
            (let [strict-res (api/verify raw-project (assoc base-opts :strict? true))]
              (is (result/ok? strict-res) label)
              (is (= (:strict_expected_exit case-spec) (get-in strict-res [:value :exit_code]))
                  (str label " strict exit_code"))))
          (when (contains? case-spec :full_audit_expected_exit)
            (let [full-res (api/verify raw-project (assoc base-opts :full-audit true))]
              (is (result/ok? full-res) label)
              (is (= (:full_audit_expected_exit case-spec) (get-in full-res [:value :exit_code]))
                  (str label " full-audit exit_code"))))
          (when (contains? case-spec :no_suppress_expected_exit)
            (let [ns-res (api/verify raw-project (assoc base-opts :no-suppress? true))]
              (is (result/ok? ns-res) label)
              (is (= (:no_suppress_expected_exit case-spec) (get-in ns-res [:value :exit_code]))
                  (str label " no-suppress exit_code"))
              (when (contains? case-spec :no_suppress_expected_suppressed_outer_churn)
                (is (= (:no_suppress_expected_suppressed_outer_churn case-spec)
                       (get-in ns-res [:value :drift :summary :suppressed_outer_churn]))
                    (str label " no-suppress suppressed_outer_churn")))
              (when (contains? case-spec :no_suppress_expected_ambient_update)
                (is (= (:no_suppress_expected_ambient_update case-spec)
                       (get-in ns-res [:value :drift :summary :ambient_update]))
                    (str label " no-suppress ambient_update"))))))

        "build"
        (let [{:keys [raw-project source-store source-inventory]} (load-fixture-inputs dir case-spec)
              opts (merge {:source-store source-store
                           :source-inventory source-inventory}
                          (extension-opts (:extensions case-spec)))
              res (api/build raw-project opts)]
          (is (result/ok? res) (str label " build error: " (pr-str (:errors res))))
          (when (result/ok? res)
            (let [files (get-in res [:value :files])]
              (when-let [exp-files (:expected_files case-spec)]
                (is (= (vec (sort exp-files)) (vec (keys files))) (str label " emitted files")))
              (doseq [[fname needles] (:file_contains case-spec)]
                (let [content (get files (name fname) "")]
                  (doseq [needle needles]
                    (is (string/includes? content needle)
                        (str label " " (name fname) " missing " (pr-str needle))))))
              (doseq [[fname needles] (:file_not_contains case-spec)]
                (let [content (get files (name fname) "")]
                  (doseq [needle needles]
                    (is (not (string/includes? content needle))
                        (str label " " (name fname) " unexpectedly contained " (pr-str needle)))))))))

        "graph"
        (let [{:keys [raw-project]} (load-fixture-inputs dir case-spec)
              clusters (api/provenance raw-project {:query :clusters})
              frontier (api/provenance raw-project {:query :frontier})
              blast (api/provenance raw-project {:query :blast-radius
                                                 :target (:blast_radius_target case-spec)})
              report (api/provenance raw-project {:query :report})
              pairs-res (api/pairs raw-project {})
              build-res (api/build raw-project {})]
          (is (result/ok? clusters) label)
          (is (result/ok? frontier) label)
          (is (result/ok? blast) label)
          (is (result/ok? report) label)
          (is (result/ok? pairs-res) label)
          (is (result/ok? build-res) label)
          (is (= (:expected_work_clusters case-spec) (count (get-in clusters [:value :works]))) label)
          (is (= (:expected_frontier case-spec) (dissoc (:value frontier) :counts)) label)
          (is (= (:expected_blast_nodes case-spec) (get-in blast [:value :nodes])) label)
          (doseq [secret (:must_not_contain case-spec)]
            (doseq [[artifact text] [["provenance.yaml" (get-in report [:value :yaml])]
                                     ["rationale.md" (get-in build-res [:value :files "rationale.md"])]
                                     ["pairs" (pr-str (:value pairs-res))]
                                     ["clusters" (pr-str (:value clusters))]
                                     ["blast-radius" (pr-str (:value blast))]]]
              (is (not (string/includes? (or text "") secret))
                  (str label " leaked " secret " in " artifact)))))

        "schema-bundle"
        (let [template-file (io/file dir (:template case-spec))
              parsed (yaml/parse-string (slurp template-file :encoding "UTF-8"))
              _ (is (result/ok? parsed) label)
              closure-mode (if (:open_allof case-spec)
                             :unevaluated-properties
                             :additional-properties)
              res (api/bundle-schema (:value parsed) {:closure-mode closure-mode})]
          (is (result/ok? res) (str label " bundle error: " (pr-str (:errors res))))
          (when (result/ok? res)
            (let [{:keys [schema json]} (:value res)
                  defs (get schema "$defs")]
              (is (= "https://json-schema.org/draft/2020-12/schema" (get schema "$schema")) label)
              (is (not (string/includes? json "/nix/store")) label)
              (is (not (string/includes? json "urn:citena:schema:")) label)
              (is (nil? (re-find #"\"\$id\"\s*:\s*\"https?://" json)) label)
              (is (nil? (re-find #"\"\$ref\"\s*:\s*\"https?://" json)) label)
              (doseq [d (:expected_defs case-spec)]
                (is (contains? defs d) (str label " missing $defs/" d)))
              (when (contains? case-spec :expected_unevaluated_properties)
                (is (= (:expected_unevaluated_properties case-spec)
                       (get schema "unevaluatedProperties"))
                    label)))))

        "pin"
        (let [sources-dir (.getPath (io/file dir (:sources_dir case-spec)))
              src-file (io/file sources-dir (:path case-spec))
              raw-bytes (Files/readAllBytes (.toPath src-file))
              sources-catalog (when-let [sf (:sources_file case-spec)]
                                (let [parsed (yaml/parse-string (slurp (io/file dir sf) :encoding "UTF-8"))
                                      decoded (schema/decode :citena/SourcesCatalog (:value parsed))]
                                  (:value (schema/validate :citena/SourcesCatalog decoded))))
              pin-opts (cond-> {}
                         (some? sources-catalog) (assoc :sources-catalog sources-catalog))
              container (when-let [sel (:html_selector case-spec)]
                          (cond-> {:kind :css :value sel}
                            (seq (:exclude case-spec)) (assoc :exclude (vec (:exclude case-spec)))
                            (some? (:container_occurrence case-spec))
                            (assoc :occurrence (:container_occurrence case-spec))))
              output-scope (when-let [os (:output_scope case-spec)]
                             (schema/decode :citena/OutputScope os))
              base-span (when (or (:exact case-spec) (and (:start case-spec) (:end case-spec)))
                          (cond-> {}
                            (:exact case-spec) (assoc :exact (:exact case-spec))
                            (:start case-spec) (assoc :startSelector {:exact (:start case-spec)})
                            (:end case-spec) (assoc :endSelector {:exact (:end case-spec)})
                            (:match_mode case-spec) (assoc :match_mode (keyword (:match_mode case-spec)))))
              pin-spec (cond-> {:source_id (:source_id case-spec)
                                :path (:path case-spec)
                                :mode (keyword (or (:citation_mode case-spec) "cite"))
                                :auto-borders (boolean (:auto_borders case-spec))}
                         (some? container) (assoc :container container)
                         (some? output-scope) (assoc :output_scope output-scope)
                         (some? base-span) (assoc :span (cond-> base-span
                                                          (some? (:occurrence case-spec))
                                                          (assoc :occurrence (:occurrence case-spec)))))]
          (when (:check_ambiguous case-spec)
            (let [amb-res (api/pin raw-bytes
                                   (-> pin-spec
                                       (assoc :auto-borders false)
                                       (update :span dissoc :occurrence))
                                   pin-opts)]
              (is (result/err? amb-res) (str label " expected ambiguous span error"))
              (is (= :anchor/ambiguous-span (-> amb-res :errors first :code)) label)
              (is (= (:expected_candidate_count case-spec)
                     (count (-> amb-res :errors first :candidates)))
                  label)))
          (let [res (api/pin raw-bytes pin-spec pin-opts)]
            (is (result/ok? res) (str label " pin error: " (pr-str (:errors res))))
            (when (result/ok? res)
              (let [{:keys [citation resolved inspect]} (:value res)
                    emitted (yaml/emit-string citation)]
                (is (result/ok? emitted) label)
                (is (result/ok? (schema/validate :citena/Citation citation)) label)
                (when-let [eq (:expected_quote case-spec)]
                  (is (= eq (:quote resolved)) (str label " quote")))
                (when-let [emm (:expected_match_mode case-spec)]
                  (is (= (keyword emm) (:match_mode resolved)) (str label " match_mode")))
                (when-let [em (:expected_mode case-spec)]
                  (is (= (keyword em) (:mode citation)) (str label " mode")))
                (when-let [evs (:expected_verified_status case-spec)]
                  (is (= (keyword evs) (:verified_status resolved)) (str label " verified_status")))
                (when-let [eec (:expected_exclude_counts case-spec)]
                  (is (= eec (:exclude_counts inspect)) (str label " exclude_counts")))
                (when-let [eee (:expected_effective_exclude case-spec)]
                  (is (= eee (:effective_exclude inspect)) (str label " effective_exclude")))
                (when-let [ece (:expected_citation_exclude case-spec)]
                  (is (= ece (get-in citation [:container :exclude])) (str label " citation exclude")))
                (when-let [eisc (:expected_ignore_span_counts case-spec)]
                  (is (= eisc (:ignore_span_counts inspect)) (str label " ignore_span_counts")))
                (when-let [ekc (:expected_kernel_contains case-spec)]
                  (is (string/includes? (or (:kernel_text inspect) "") ekc)
                      (str label " kernel_text missing " (pr-str ekc))))))))

        "snapshot-check"
        (let [{:keys [raw-project source-store]} (load-fixture-inputs dir case-spec)
              cand-bytes (Files/readAllBytes (.toPath (io/file dir (:candidate case-spec))))
              base-opts (cond-> {:source-id (:source_id case-spec)
                                 :source-store source-store
                                 :kernel-only? (boolean (:kernel_only case-spec))
                                 :show-private (boolean (:show_private case-spec))}
                          (some? (:path case-spec)) (assoc :path (:path case-spec)))
              res (api/check-snapshot raw-project cand-bytes base-opts)]
          (is (result/ok? res) (str label " check-snapshot error: " (pr-str (:errors res))))
          (when (result/ok? res)
            (let [rep (:value res)]
              (is (= (keyword (:expected_verdict case-spec)) (:verdict rep)) (str label " verdict"))
              (is (= (:expected_raw_changed case-spec) (:raw_changed rep)) (str label " raw_changed"))
              (is (= (:expected_kernel_changed case-spec) (:kernel_changed rep)) (str label " kernel_changed"))
              (is (= (:expected_should_update case-spec) (:should_update rep)) (str label " should_update"))
              (is (= (if (:should_update rep) 1 0) (:expected_exit case-spec)) (str label " exit contract"))
              (when (contains? case-spec :expected_files_parsed)
                (is (= (:expected_files_parsed case-spec) (get-in rep [:stats :files_parsed]))
                    (str label " files_parsed")))
              (when (contains? case-spec :expected_affected_citation_ids)
                (is (= (:expected_affected_citation_ids case-spec) (:affected_citation_ids rep))
                    (str label " affected_citation_ids")))))
          (when (contains? case-spec :kernel_only_expected_exit)
            (let [ko-res (api/check-snapshot raw-project cand-bytes (assoc base-opts :kernel-only? true))]
              (is (result/ok? ko-res) label)
              (when (result/ok? ko-res)
                (let [ko (:value ko-res)]
                  (is (= (:kernel_only_expected_should_update case-spec) (:should_update ko))
                      (str label " kernel-only should_update"))
                  (is (= (if (:should_update ko) 1 0) (:kernel_only_expected_exit case-spec))
                      (str label " kernel-only exit")))))))

        "route"
        (let [cfg-file (io/file dir "citena.yaml")
              proj-routes (when (.exists cfg-file)
                            (let [raw-cfg (fs/read-yaml-file (.getPath cfg-file) {:key-fn keyword})]
                              (assert (result/ok? raw-cfg) label)
                              (:routes (:value raw-cfg))))
              ucfg-file (io/file dir "user-config.yaml")
              user-routes (when (.exists ucfg-file)
                            (let [raw-u (fs/read-yaml-file (.getPath ucfg-file) {:key-fn keyword})]
                              (assert (result/ok? raw-u) label)
                              (:routes (:value raw-u))))
              res (api/route-url (:url case-spec)
                                 (cond-> {:show-private (boolean (:show_private case-spec))}
                                   (some? user-routes) (assoc :user-routes user-routes)
                                   (some? proj-routes) (assoc :project-routes proj-routes)))]
          (if (zero? (:expected_exit case-spec))
            (do
              (is (result/ok? res) (str label " route error: " (pr-str (:errors res))))
              (when (result/ok? res)
                (let [m (:value res)]
                  (when-let [rid (:expected_route_id case-spec)]
                    (is (= rid (:route_id m)) (str label " route_id")))
                  (when-let [layer (:expected_layer case-spec)]
                    (is (= (keyword layer) (:layer m)) (str label " layer")))
                  (when-let [prov (:expected_provider case-spec)]
                    (is (= prov (:provider m)) (str label " provider")))
                  (when-let [pres (:expected_presentation_url case-spec)]
                    (is (= pres (:presentation_url m)) (str label " presentation_url")))
                  (when-let [tgt (:expected_target case-spec)]
                    (is (= (update-keys tgt name) (:target m)) (str label " target"))))))
            (do
              (is (result/err? res) (str label " expected route error"))
              (when-let [ec (:expected_error_code case-spec)]
                (is (some #(= ec (name (:code %))) (:errors res))
                    (str label " expected error code " ec ", got " (pr-str (:errors res))))))))

        "capture"
        (let [out-dir (.toFile (Files/createTempDirectory "citena-conf-cap-" (into-array FileAttribute [])))
              stub-path (.getPath (io/file dir (:stub_script case-spec)))]
          (try
            (let [res (cli/run-cli ["snapshot" "capture" (:url case-spec)
                                    "--out" (.getPath out-dir)
                                    "--source-id" (:source_id case-spec)
                                    "--capture-cmd" (str (:provider case-spec) "=" stub-path)
                                    "--format" "json"])
                  parsed (json/parse-string (:out res) true)]
              (is (= (:expected_exit case-spec) (:exit res)) (str label " capture exit: " (:err res)))
              (when (zero? (:expected_exit case-spec))
                (is (= (:expected_path case-spec) (:path parsed)) (str label " capture path"))
                (is (= (:expected_provider case-spec) (get-in parsed [:route :provider])) (str label " capture provider"))
                (is (= (:expected_presentation_url case-spec)
                       (get-in parsed [:source_entry :witness :presentation_url]))
                    (str label " capture presentation_url"))
                (is (.exists (io/file out-dir (:expected_path case-spec))) (str label " snapshot written"))))
            (finally
              (doseq [^File f (reverse (file-seq out-dir))]
                (.delete f)))))

        "normalizer"
        ;; Exercised directly by `citena.normalizer-conformance-test` and
        ;; `checks.<system>.normalizer-conformance`.
        nil

        "render"
        (let [{:keys [raw-project source-store source-inventory]} (load-fixture-inputs dir case-spec)
              enf-res (when-let [ef (:enforcement case-spec)]
                        (fs/read-yaml-file (.getPath (io/file dir ef))))
              _ (when enf-res (is (result/ok? enf-res) (str label " enforcement read error")))
              vm-res (api/view-model raw-project
                                     (cond-> {:source-store source-store
                                              :source-inventory source-inventory}
                                       enf-res (assoc :enforcement (:value enf-res))))]
          (is (result/ok? vm-res) (str label " view-model error: " (pr-str (:errors vm-res))))
          (when (result/ok? vm-res)
            (let [vm (:value vm-res)
                  md-res (emit-citations/render-result vm)
                  staged? (and (some? (io/resource "citena/viewer/viewer.js"))
                               (some? (io/resource "citena/viewer/viewer.css")))
                  html-opts (if staged?
                              {}
                              {:viewer-js "console.log('conformance-stub');"
                               :viewer-css "body{}"})
                  sf-res (emit-html/render-single-file vm html-opts)
                  dir-res (emit-html/render-directory vm html-opts)]
              (when (contains? case-spec :expected_total)
                (is (= (:expected_total case-spec) (get-in vm [:summary :total])) (str label " total")))
              (when-let [exp-orig (:expected_origin case-spec)]
                (is (= exp-orig (get-in vm [:summary :origin])) (str label " origin")))
              (when-let [exp-enf (:expected_enforcement case-spec)]
                (is (= exp-enf (get-in vm [:summary :enforcement])) (str label " enforcement")))
              (is (result/ok? md-res) (str label " citations-md error"))
              (when (result/ok? md-res)
                (doseq [needle (:md_contains case-spec)]
                  (is (string/includes? (:value md-res) needle)
                      (str label " md missing " (pr-str needle)))))
              (is (result/ok? sf-res) (str label " single-file html error"))
              (when (result/ok? sf-res)
                (is (string/includes? (:value sf-res) "<div id=\"citena-viewer-root\"></div>") label)
                (is (string/includes? (:value sf-res) "<script id=\"citena-view-model\" type=\"application/json\">") label))
              (is (result/ok? dir-res) (str label " directory html error"))
              (when (result/ok? dir-res)
                (is (= ["index.html" "view-model.json" "viewer.css" "viewer.js"]
                       (vec (keys (:value dir-res))))
                    label)))))

        (throw (ex-info (str "Unknown conformance fixture kind: " (:kind case-spec))
                        {:dir label}))))))

(deftest conformance-suite-in-process-test
  (let [dirs (discover-fixture-dirs default-fixtures-dir)]
    (is (seq dirs) "Expected conformance fixtures under spec/fixtures/")
    (doseq [dir dirs]
      (run-in-process-fixture! dir))))

(defn- exec-bin
  ([argv]
   (exec-bin argv nil))
  ([argv ^File cwd]
   (let [pb (ProcessBuilder. ^List (mapv str argv))
         _ (when cwd (.directory pb cwd))
         proc (.start pb)
         out-baos (ByteArrayOutputStream.)
         err-baos (ByteArrayOutputStream.)
         out-f (future (.transferTo (.getInputStream proc) out-baos))
         err-f (future (.transferTo (.getErrorStream proc) err-baos))
         code (.waitFor proc)]
     @out-f
     @err-f
     {:exit code
      :out (String. (.toByteArray out-baos) StandardCharsets/UTF_8)
      :err (String. (.toByteArray err-baos) StandardCharsets/UTF_8)})))

(defn- delete-tree!
  [^File root]
  (when (.exists root)
    (doseq [^File f (reverse (file-seq root))]
      (.delete f))))

(defn- assert-eq!
  [msg expected actual]
  (when (not= expected actual)
    (throw (ex-info msg {:expected expected :actual actual}))))

(defn- send-conformance-http
  [^HttpClient client method url]
  (let [builder (-> (HttpRequest/newBuilder (URI/create url))
                    (.timeout (Duration/ofSeconds 5)))
        req (case method
              "GET" (.GET builder)
              "HEAD" (.method builder "HEAD" (HttpRequest$BodyPublishers/noBody))
              "POST" (.POST builder (HttpRequest$BodyPublishers/ofString "{}"))
              (.method builder method (HttpRequest$BodyPublishers/noBody)))
        ^HttpResponse resp (.send client (.build req) (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode resp)
     :body (.body resp)
     :headers (into {}
                    (map (fn [[k vs]] [(string/lower-case k) (first vs)]))
                    (.map (.headers resp)))}))

(defn- run-serve-smoke-check!
  [label bin-path serve-args expected-vm-json]
  (let [pb (ProcessBuilder. ^List (mapv str (concat [bin-path "serve"] serve-args)))
        proc (.start pb)
        err-baos (ByteArrayOutputStream.)
        err-f (future (.transferTo (.getErrorStream proc) err-baos))
        stdout-reader (BufferedReader. (InputStreamReader. (.getInputStream proc) StandardCharsets/UTF_8))
        first-line-f (future (.readLine stdout-reader))]
    (try
      (let [first-line (deref first-line-f 15000 ::timeout)]
        (when (or (= ::timeout first-line) (nil? first-line))
          (throw (ex-info (str "CLI serve failed to print startup URL in " label)
                          {:line first-line
                           :alive (.isAlive proc)
                           :err (String. (.toByteArray err-baos) StandardCharsets/UTF_8)})))
        (let [info (json/parse-string first-line true)
              url (:url info)
              base (when (and (string? url) (string/ends-with? url "/"))
                     (subs url 0 (dec (count url))))
              client (-> (HttpClient/newBuilder)
                         (.connectTimeout (Duration/ofSeconds 5))
                         (.build))]
          (when-not (and (string? base)
                         (string/starts-with? base "http://127.0.0.1:")
                         (pos? (long (or (:port info) 0))))
            (throw (ex-info (str "Unexpected CLI serve startup banner in " label) {:info info})))
          (let [r-root (send-conformance-http client "GET" (str base "/"))
                r-head (send-conformance-http client "HEAD" (str base "/"))
                r-idx (send-conformance-http client "GET" (str base "/index.html"))
                r-js (send-conformance-http client "GET" (str base "/viewer.js"))
                r-css (send-conformance-http client "GET" (str base "/viewer.css"))
                r-vm (send-conformance-http client "GET" (str base "/view-model.json"))
                r-post (send-conformance-http client "POST" (str base "/view-model.json"))
                r-404 (send-conformance-http client "GET" (str base "/does-not-exist"))]
            (doseq [[route-label resp] [["GET /" r-root] ["HEAD /" r-head] ["GET /index.html" r-idx]
                                        ["GET /viewer.js" r-js] ["GET /viewer.css" r-css]
                                        ["GET /view-model.json" r-vm]]]
              (assert-eq! (str "CLI serve " route-label " status in " label) 200 (:status resp))
              (assert-eq! (str "CLI serve " route-label " CSP in " label)
                          http-server/content-security-policy
                          (get-in resp [:headers "content-security-policy"]))
              (assert-eq! (str "CLI serve " route-label " nosniff in " label)
                          "nosniff"
                          (get-in resp [:headers "x-content-type-options"])))
            (when-not (string/includes? (:body r-root) "citena-viewer-root")
              (throw (ex-info (str "CLI serve GET / missing mount root in " label) {})))
            (assert-eq! (str "CLI serve HEAD / empty body in " label) "" (:body r-head))
            (when-not (> (count (:body r-js)) 1000)
              (throw (ex-info (str "CLI serve GET /viewer.js unexpectedly small in " label)
                              {:len (count (:body r-js))})))
            (when-not (string/includes? (:body r-css) "tailwindcss")
              (throw (ex-info (str "CLI serve GET /viewer.css missing Tailwind marker in " label) {})))
            (assert-eq! (str "CLI serve GET /view-model.json parity in " label)
                        expected-vm-json
                        (:body r-vm))
            (assert-eq! (str "CLI serve POST /view-model.json status in " label) 405 (:status r-post))
            (assert-eq! (str "CLI serve POST Allow header in " label) "GET, HEAD" (get-in r-post [:headers "allow"]))
            (assert-eq! (str "CLI serve GET /does-not-exist status in " label) 404 (:status r-404)))))
      (finally
        (.destroy proc)
        (let [exited? (.waitFor proc 10 TimeUnit/SECONDS)]
          (when-not exited?
            (.destroyForcibly proc)
            (throw (ex-info (str "CLI serve did not shut down cleanly on SIGTERM in " label) {}))))
        @err-f))))

(defn- run-cli-fixture!
  [bin-path ^File dir]
  (let [label (.getPath dir)
        case-spec (read-case dir)
        source-args (vec (mapcat (fn [spec] ["--source" spec])
                                 (fixture-source-specs dir case-spec)))]
    (case (:kind case-spec)
      "verify"
      (let [auto? (boolean (:auto_discover case-spec))
            base-args (concat [bin-path "verify"]
                              (when-not auto? ["--project" (.getPath dir)])
                              ["--format" "json"]
                              source-args
                              (when (:graph_only case-spec) ["--graph-only"])
                              (when (:as_of case-spec) ["--as-of" (:as_of case-spec)])
                              (if (:strict case-spec) ["--strict"] ["--no-strict"])
                              (when (:full_audit case-spec) ["--full-audit"]))
            res (exec-bin base-args (when auto? dir))
            parsed (json/parse-string (:out res) true)]
        (assert-eq! (str "CLI verify exit mismatch in " label)
                    (:expected_exit case-spec)
                    (:exit res))
        (if (contains? case-spec :expected_error_code)
          (when-not (some #(= (:expected_error_code case-spec)
                              (when-let [c (:code %)] (name (keyword c))))
                          (:errors parsed))
            (throw (ex-info (str "CLI verify error code mismatch in " label)
                            {:expected (:expected_error_code case-spec) :actual parsed})))
          (do
            (assert-eq! (str "CLI verify exit_code mismatch in " label)
                        (:expected_exit case-spec)
                        (:exit_code parsed))
            (when (contains? case-spec :expected_drift_status)
              (assert-eq! (str "CLI verify drift status mismatch in " label)
                          (:expected_drift_status case-spec)
                          (get-in parsed [:drift :results 0 :status])))
            (when (contains? case-spec :expected_reason)
              (assert-eq! (str "CLI verify drift reason mismatch in " label)
                          (:expected_reason case-spec)
                          (get-in parsed [:drift :results 0 :reason])))
            (when (contains? case-spec :expected_rewrap_only)
              (assert-eq! (str "CLI verify rewrap_only mismatch in " label)
                          (:expected_rewrap_only case-spec)
                          (get-in parsed [:drift :results 0 :rewrap_only])))
            (when (contains? case-spec :expected_rejected_alerts)
              (assert-eq! (str "CLI verify rejected_alerts mismatch in " label)
                          (:expected_rejected_alerts case-spec)
                          (get-in parsed [:drift :summary :rejected_alerts])))
            (when (contains? case-spec :expected_watch_gaps)
              (assert-eq! (str "CLI verify watch_gaps mismatch in " label)
                          (:expected_watch_gaps case-spec)
                          (get-in parsed [:drift :summary :watch_gaps])))
            (when (contains? case-spec :expected_unanchored_count)
              (assert-eq! (str "CLI verify unanchored count mismatch in " label)
                          (:expected_unanchored_count case-spec)
                          (get-in parsed [:drift :summary :unanchored])))
            (when (contains? case-spec :expected_suppressed_outer_churn)
              (assert-eq! (str "CLI verify suppressed_outer_churn mismatch in " label)
                          (:expected_suppressed_outer_churn case-spec)
                          (get-in parsed [:drift :summary :suppressed_outer_churn])))
            (when-let [exp-codes (:expected_policy_finding_codes case-spec)]
              (assert-eq! (str "CLI verify policy_findings codes mismatch in " label)
                          (vec exp-codes)
                          (mapv :code (:policy_findings parsed))))
            (when-let [exp-stats (:expected_stats case-spec)]
              (assert-eq! (str "CLI verify drift stats mismatch in " label)
                          exp-stats
                          (get-in parsed [:drift :stats])))
            (when-let [exp-results (:expected_results case-spec)]
              (assert-eq! (str "CLI verify drift result count mismatch in " label)
                          (count exp-results)
                          (count (get-in parsed [:drift :results])))
              (doseq [[idx exp] (map-indexed vector exp-results)]
                (let [actual (get-in parsed [:drift :results idx])]
                  (when (contains? exp :status)
                    (assert-eq! (str "CLI verify result[" idx "] status mismatch in " label)
                                (:status exp)
                                (:status actual)))
                  (when (contains? exp :reason)
                    (assert-eq! (str "CLI verify result[" idx "] reason mismatch in " label)
                                (:reason exp)
                                (:reason actual)))
                  (when (contains? exp :evaluated_to)
                    (assert-eq! (str "CLI verify result[" idx "] evaluated_to mismatch in " label)
                                (:evaluated_to exp)
                                (:evaluated_to actual)))
                  (when (contains? exp :short_circuited)
                    (assert-eq! (str "CLI verify result[" idx "] short_circuited mismatch in " label)
                                (:short_circuited exp)
                                (:short_circuited actual)))
                  (when (contains? exp :outer_churn_suppressed)
                    (assert-eq! (str "CLI verify result[" idx "] outer_churn_suppressed mismatch in " label)
                                (:outer_churn_suppressed exp)
                                (:outer_churn_suppressed actual)))
                  (when (contains? exp :failed)
                    (assert-eq! (str "CLI verify result[" idx "] failed mismatch in " label)
                                (:failed exp)
                                (:failed actual))))))
            (when (contains? case-spec :expected_ledger_expired)
              (assert-eq! (str "CLI verify ledger expired mismatch in " label)
                          (:expected_ledger_expired case-spec)
                          (get-in parsed [:ledgers 0 :summary :expired])))
            (when (contains? case-spec :expected_ledger_changed)
              (assert-eq! (str "CLI verify ledger changed mismatch in " label)
                          (:expected_ledger_changed case-spec)
                          (get-in parsed [:ledgers 0 :summary :changed])))))
        (when (contains? case-spec :strict_expected_exit)
          (let [strict-args (concat [bin-path "verify" "--project" (.getPath dir) "--format" "json" "--strict"]
                                    source-args
                                    (when (:as_of case-spec) ["--as-of" (:as_of case-spec)]))
                s-res (exec-bin strict-args)]
            (assert-eq! (str "CLI verify --strict exit mismatch in " label)
                        (:strict_expected_exit case-spec)
                        (:exit s-res))))
        (when (contains? case-spec :full_audit_expected_exit)
          (let [fa-args (concat [bin-path "verify" "--project" (.getPath dir) "--format" "json" "--full-audit"]
                                source-args
                                (if (:strict case-spec) ["--strict"] ["--no-strict"])
                                (when (:as_of case-spec) ["--as-of" (:as_of case-spec)]))
                fa-res (exec-bin fa-args)]
            (assert-eq! (str "CLI verify --full-audit exit mismatch in " label)
                        (:full_audit_expected_exit case-spec)
                        (:exit fa-res))))
        (when (contains? case-spec :no_suppress_expected_exit)
          (let [ns-args (concat [bin-path "verify" "--project" (.getPath dir) "--format" "json" "--no-suppress"]
                                source-args
                                (if (:strict case-spec) ["--strict"] ["--no-strict"])
                                (when (:as_of case-spec) ["--as-of" (:as_of case-spec)]))
                ns-res (exec-bin ns-args)
                ns-json (json/parse-string (:out ns-res) true)]
            (assert-eq! (str "CLI verify --no-suppress exit mismatch in " label)
                        (:no_suppress_expected_exit case-spec)
                        (:exit ns-res))
            (when (contains? case-spec :no_suppress_expected_suppressed_outer_churn)
              (assert-eq! (str "CLI verify --no-suppress suppressed_outer_churn mismatch in " label)
                          (:no_suppress_expected_suppressed_outer_churn case-spec)
                          (get-in ns-json [:drift :summary :suppressed_outer_churn])))
            (when (contains? case-spec :no_suppress_expected_ambient_update)
              (assert-eq! (str "CLI verify --no-suppress ambient_update mismatch in " label)
                          (:no_suppress_expected_ambient_update case-spec)
                          (get-in ns-json [:drift :summary :ambient_update]))))))

      "build"
      (let [out-dir (.toFile (Files/createTempDirectory "citena-conf-out-" (into-array FileAttribute [])))]
        (try
          (let [args (concat [bin-path "build" "--project" (.getPath dir) "--out" (.getPath out-dir)]
                             source-args)
                res (exec-bin args)]
            (assert-eq! (str "CLI build exit mismatch in " label)
                        (:expected_exit case-spec)
                        (:exit res))
            (when-let [exp-files (:expected_files case-spec)]
              (let [root-path (.toPath out-dir)
                    actual-files (->> (file-seq out-dir)
                                      (filter #(.isFile ^File %))
                                      (map #(str (.relativize root-path (.toPath ^File %))))
                                      sort
                                      vec)]
                (assert-eq! (str "CLI build expected_files mismatch in " label)
                            (vec (sort exp-files))
                            actual-files)))
            (doseq [[fname needles] (:file_contains case-spec)]
              (let [content (slurp (io/file out-dir (name fname)) :encoding "UTF-8")]
                (doseq [needle needles]
                  (when-not (string/includes? content needle)
                    (throw (ex-info (str "CLI build missing text in " label)
                                    {:file (name fname) :needle needle}))))))
            (doseq [[fname needles] (:file_not_contains case-spec)]
              (let [f (io/file out-dir (name fname))
                    content (if (.exists f) (slurp f :encoding "UTF-8") "")]
                (doseq [needle needles]
                  (when (string/includes? content needle)
                    (throw (ex-info (str "CLI build unexpectedly contained text in " label)
                                    {:file (name fname) :needle needle})))))))
          (finally
            (delete-tree! out-dir))))

      "graph"
      (let [out-dir (.toFile (Files/createTempDirectory "citena-conf-graph-" (into-array FileAttribute [])))]
        (try
          (let [rep (exec-bin [bin-path "provenance" "--project" (.getPath dir) "--query" "report"])
                clu (exec-bin [bin-path "provenance" "--project" (.getPath dir) "--query" "clusters" "--format" "json"])
                fro (exec-bin [bin-path "provenance" "--project" (.getPath dir) "--query" "frontier" "--format" "json"])
                bla (exec-bin [bin-path "provenance" "--project" (.getPath dir) "--query" "blast-radius"
                               "--target" (:blast_radius_target case-spec) "--format" "json"])
                prs (exec-bin [bin-path "pairs" "--project" (.getPath dir) "--format" "json"])
                bld (exec-bin [bin-path "build" "--project" (.getPath dir) "--out" (.getPath out-dir)])]
            (doseq [[name-s r] [["report" rep] ["clusters" clu] ["frontier" fro]
                                ["blast-radius" bla] ["pairs" prs] ["build" bld]]]
              (assert-eq! (str "CLI graph " name-s " exit mismatch in " label)
                          (:expected_exit case-spec)
                          (:exit r)))
            (let [clu-json (json/parse-string (:out clu) true)
                  fro-json (json/parse-string (:out fro) true)
                  bla-json (json/parse-string (:out bla) true)]
              (assert-eq! (str "CLI graph work clusters mismatch in " label)
                          (:expected_work_clusters case-spec)
                          (count (:works clu-json)))
              (assert-eq! (str "CLI graph frontier mismatch in " label)
                          (:expected_frontier case-spec)
                          (dissoc fro-json :counts))
              (assert-eq! (str "CLI graph blast-radius mismatch in " label)
                          (:expected_blast_nodes case-spec)
                          (:nodes bla-json)))
            (doseq [secret (:must_not_contain case-spec)]
              (doseq [[name-s text] [["report" (:out rep)]
                                     ["clusters" (:out clu)]
                                     ["frontier" (:out fro)]
                                     ["blast-radius" (:out bla)]
                                     ["pairs" (:out prs)]
                                     ["rationale.md" (slurp (io/file out-dir "rationale.md") :encoding "UTF-8")]]]
                (when (string/includes? text secret)
                  (throw (ex-info (str "CLI graph leaked private path in " label)
                                  {:artifact name-s :secret secret}))))))
          (finally
            (delete-tree! out-dir))))

      "schema-bundle"
      (let [out-dir (.toFile (Files/createTempDirectory "citena-conf-bundle-" (into-array FileAttribute [])))
            out-file (.getPath (io/file out-dir "bundled.schema.json"))
            template-path (.getPath (io/file dir (:template case-spec)))
            open-args (if (:open_allof case-spec) ["--open-allof"] [])]
        (try
          (let [res (exec-bin (concat [bin-path "schema" "bundle" "--input" template-path "--out" out-file]
                                      open-args))
                chk (exec-bin (concat [bin-path "schema" "bundle" "--input" template-path "--out" out-file "--check"]
                                      open-args))
                bundled-str (slurp out-file :encoding "UTF-8")
                parsed (json/parse-string bundled-str)]
            (assert-eq! (str "CLI schema bundle exit mismatch in " label)
                        (:expected_exit case-spec)
                        (:exit res))
            (assert-eq! (str "CLI schema bundle --check exit mismatch in " label)
                        0
                        (:exit chk))
            (assert-eq! (str "CLI schema bundle $schema mismatch in " label)
                        "https://json-schema.org/draft/2020-12/schema"
                        (get parsed "$schema"))
            (when (string/includes? bundled-str "/nix/store")
              (throw (ex-info (str "CLI schema bundle leaked /nix/store in " label) {})))
            (when (string/includes? bundled-str "urn:citena:schema:")
              (throw (ex-info (str "CLI schema bundle left unresolved urn:citena:schema: in " label) {})))
            (when (re-find #"\"\$(?:id|ref)\"\s*:\s*\"https?://" bundled-str)
              (throw (ex-info (str "CLI schema bundle contained remote $id/$ref in " label) {})))
            (doseq [d (:expected_defs case-spec)]
              (when-not (contains? (get parsed "$defs") d)
                (throw (ex-info (str "CLI schema bundle missing $defs/" d " in " label) {}))))
            (when (contains? case-spec :expected_unevaluated_properties)
              (assert-eq! (str "CLI schema bundle unevaluatedProperties mismatch in " label)
                          (:expected_unevaluated_properties case-spec)
                          (get parsed "unevaluatedProperties"))))
          (finally
            (delete-tree! out-dir))))

      "pin"
      (let [base-args (concat [bin-path "pin"]
                              source-args
                              (when-let [sf (:sources_file case-spec)]
                                ["--sources" (.getPath (io/file dir sf))])
                              ["--source-id" (:source_id case-spec)
                               "--path" (:path case-spec)]
                              (when-let [cm (:citation_mode case-spec)]
                                ["--mode" cm])
                              (when-let [sel (:html_selector case-spec)]
                                ["--html-selector" sel])
                              (mapcat (fn [ex] ["--exclude" ex]) (:exclude case-spec))
                              (when-let [co (:container_occurrence case-spec)]
                                ["--container-occurrence" (str co)])
                              (when-let [os (:output_scope case-spec)]
                                (case (:kind os)
                                  "columns"
                                  (concat ["--scope-columns" (string/join "," (map str (:columns os)))]
                                          (when-let [d (:delimiter os)] ["--scope-delimiter" (str d)])
                                          (when (contains? os :header_row) ["--scope-header-row" (str (:header_row os))])
                                          (when-let [kc (:key_column os)] ["--scope-key-column" (str kc)])
                                          (when-let [rk (:row_key os)] ["--scope-row-key" (str rk)])
                                          (when-let [j (:join os)] ["--scope-join" (str j)]))
                                  "border_section" ["--scope-start" (:start os) "--scope-end" (:end os)]
                                  []))
                              (when-let [ex (:exact case-spec)] ["--exact" ex])
                              (when-let [st (:start case-spec)] ["--start" st])
                              (when-let [en (:end case-spec)] ["--end" en])
                              (when-let [mm (:match_mode case-spec)] ["--match-mode" mm]))]
        (when (:check_ambiguous case-spec)
          (let [amb (exec-bin (concat base-args ["--format" "json"]))
                amb-json (json/parse-string (:out amb) true)]
            (assert-eq! (str "CLI pin ambiguous exit mismatch in " label)
                        (:expected_ambiguous_exit case-spec)
                        (:exit amb))
            (assert-eq! (str "CLI pin ambiguous candidate count mismatch in " label)
                        (:expected_candidate_count case-spec)
                        (count (get-in amb-json [:errors 0 :candidates])))))
        (let [full-args (concat base-args
                                (when-let [occ (:occurrence case-spec)] ["--occurrence" (str occ)])
                                (when (:auto_borders case-spec) ["--auto-borders"]))
              yaml-res (exec-bin full-args)
              json-res (exec-bin (concat full-args ["--format" "json"]))
              parsed-yaml (yaml/parse-string (:out yaml-res))
              parsed-json (json/parse-string (:out json-res) true)]
          (assert-eq! (str "CLI pin yaml exit mismatch in " label)
                      (:expected_exit case-spec)
                      (:exit yaml-res))
          (assert-eq! (str "CLI pin json exit mismatch in " label)
                      (:expected_exit case-spec)
                      (:exit json-res))
          (when-not (result/ok? parsed-yaml)
            (throw (ex-info (str "CLI pin YAML output failed parse in " label)
                            {:out (:out yaml-res) :errors (:errors parsed-yaml)})))
          (let [decoded (schema/decode :citena/Citation (:value parsed-yaml))
                validated (schema/validate :citena/Citation decoded)]
            (when-not (result/ok? validated)
              (throw (ex-info (str "CLI pin YAML output failed :citena/Citation validation in " label)
                              {:errors (:errors validated)}))))
          (when-let [eq (:expected_quote case-spec)]
            (assert-eq! (str "CLI pin quote mismatch in " label)
                        eq
                        (get-in parsed-json [:resolved :quote])))
          (when-let [emm (:expected_match_mode case-spec)]
            (assert-eq! (str "CLI pin match_mode mismatch in " label)
                        emm
                        (get-in parsed-json [:resolved :match_mode])))
          (when-let [em (:expected_mode case-spec)]
            (assert-eq! (str "CLI pin mode mismatch in " label)
                        em
                        (get-in parsed-json [:citation :mode])))
          (when-let [evs (:expected_verified_status case-spec)]
            (assert-eq! (str "CLI pin verified_status mismatch in " label)
                        evs
                        (get-in parsed-json [:resolved :verified_status])))
          (when-let [eec (:expected_exclude_counts case-spec)]
            (assert-eq! (str "CLI pin exclude_counts mismatch in " label)
                        eec
                        (get-in parsed-json [:inspect :exclude_counts])))
          (when-let [eee (:expected_effective_exclude case-spec)]
            (assert-eq! (str "CLI pin effective_exclude mismatch in " label)
                        eee
                        (get-in parsed-json [:inspect :effective_exclude])))
          (when-let [ece (:expected_citation_exclude case-spec)]
            (assert-eq! (str "CLI pin citation exclude mismatch in " label)
                        ece
                        (get-in parsed-json [:citation :container :exclude])))
          (when-let [eisc (:expected_ignore_span_counts case-spec)]
            (assert-eq! (str "CLI pin ignore_span_counts mismatch in " label)
                        eisc
                        (get-in parsed-json [:inspect :ignore_span_counts])))
          (when-let [ekc (:expected_kernel_contains case-spec)]
            (when-not (string/includes? (or (get-in parsed-json [:inspect :kernel_text]) "") ekc)
              (throw (ex-info (str "CLI pin kernel_text missing expected substring in " label)
                              {:expected ekc :actual (get-in parsed-json [:inspect :kernel_text])}))))))

      "snapshot-check"
      (let [base-args (concat [bin-path "snapshot" "check"
                               "--project" (.getPath dir)
                               "--source-id" (:source_id case-spec)
                               "--candidate" (.getPath (io/file dir (:candidate case-spec)))
                               "--format" "json"]
                              source-args
                              (when-let [p (:path case-spec)] ["--path" p])
                              (when (:kernel_only case-spec) ["--kernel-only"])
                              (when (:show_private case-spec) ["--show-private"]))
            res (exec-bin base-args)
            parsed (json/parse-string (:out res) true)]
        (assert-eq! (str "CLI snapshot check exit mismatch in " label)
                    (:expected_exit case-spec)
                    (:exit res))
        (assert-eq! (str "CLI snapshot check verdict mismatch in " label)
                    (:expected_verdict case-spec)
                    (:verdict parsed))
        (assert-eq! (str "CLI snapshot check raw_changed mismatch in " label)
                    (:expected_raw_changed case-spec)
                    (:raw_changed parsed))
        (assert-eq! (str "CLI snapshot check kernel_changed mismatch in " label)
                    (:expected_kernel_changed case-spec)
                    (:kernel_changed parsed))
        (assert-eq! (str "CLI snapshot check should_update mismatch in " label)
                    (:expected_should_update case-spec)
                    (:should_update parsed))
        (when (contains? case-spec :expected_files_parsed)
          (assert-eq! (str "CLI snapshot check files_parsed mismatch in " label)
                      (:expected_files_parsed case-spec)
                      (get-in parsed [:stats :files_parsed])))
        (when (contains? case-spec :expected_affected_citation_ids)
          (assert-eq! (str "CLI snapshot check affected_citation_ids mismatch in " label)
                      (:expected_affected_citation_ids case-spec)
                      (:affected_citation_ids parsed)))
        (when (contains? case-spec :kernel_only_expected_exit)
          (let [ko-res (exec-bin (concat base-args ["--kernel-only"]))
                ko-json (json/parse-string (:out ko-res) true)]
            (assert-eq! (str "CLI snapshot check --kernel-only exit mismatch in " label)
                        (:kernel_only_expected_exit case-spec)
                        (:exit ko-res))
            (assert-eq! (str "CLI snapshot check --kernel-only should_update mismatch in " label)
                        (:kernel_only_expected_should_update case-spec)
                        (:should_update ko-json)))))

      "route"
      (let [ucfg-file (io/file dir "user-config.yaml")
            args (concat [bin-path "route" (:url case-spec)
                          "--project" (.getPath dir)
                          "--format" "json"]
                         (when (.exists ucfg-file) ["--user-config" (.getPath ucfg-file)])
                         (when (:show_private case-spec) ["--show-private"]))
            res (exec-bin args)
            parsed (json/parse-string (:out res) true)]
        (assert-eq! (str "CLI route exit mismatch in " label)
                    (:expected_exit case-spec)
                    (:exit res))
        (when (zero? (:expected_exit case-spec))
          (when-let [rid (:expected_route_id case-spec)]
            (assert-eq! (str "CLI route route_id mismatch in " label) rid (:route_id parsed)))
          (when-let [layer (:expected_layer case-spec)]
            (assert-eq! (str "CLI route layer mismatch in " label) layer (:layer parsed)))
          (when-let [prov (:expected_provider case-spec)]
            (assert-eq! (str "CLI route provider mismatch in " label) prov (:provider parsed)))
          (when-let [pres (:expected_presentation_url case-spec)]
            (assert-eq! (str "CLI route presentation_url mismatch in " label) pres (:presentation_url parsed)))))

      "capture"
      (let [out-dir (.toFile (Files/createTempDirectory "citena-cli-conf-cap-" (into-array FileAttribute [])))
            stub-path (.getPath (io/file dir (:stub_script case-spec)))]
        (try
          (let [res (exec-bin [bin-path "snapshot" "capture" (:url case-spec)
                               "--out" (.getPath out-dir)
                               "--source-id" (:source_id case-spec)
                               "--capture-cmd" (str (:provider case-spec) "=" stub-path)
                               "--format" "json"])
                parsed (json/parse-string (:out res) true)]
            (assert-eq! (str "CLI capture exit mismatch in " label)
                        (:expected_exit case-spec)
                        (:exit res))
            (when (zero? (:expected_exit case-spec))
              (assert-eq! (str "CLI capture path mismatch in " label)
                          (:expected_path case-spec)
                          (:path parsed))
              (assert-eq! (str "CLI capture provider mismatch in " label)
                          (:expected_provider case-spec)
                          (get-in parsed [:route :provider]))
              (assert-eq! (str "CLI capture presentation_url mismatch in " label)
                          (:expected_presentation_url case-spec)
                          (get-in parsed [:source_entry :witness :presentation_url]))
              (when-not (.exists (io/file out-dir (:expected_path case-spec)))
                (throw (ex-info (str "CLI capture snapshot missing in " label) {})))))
          (finally
            (delete-tree! out-dir))))

      "render"
      (let [out-dir (.toFile (Files/createTempDirectory "citena-cli-conf-render-" (into-array FileAttribute [])))
            common-args (concat ["--project" (.getPath dir)]
                                source-args
                                (when-let [ef (:enforcement case-spec)]
                                  ["--enforcement" (.getPath (io/file dir ef))])
                                ["--no-cache"])]
        (try
          (let [json-res (exec-bin (concat [bin-path "render" "--format" "json"] common-args))
                md-res (exec-bin (concat [bin-path "render" "--format" "md"] common-args))
                sf-res (exec-bin (concat [bin-path "render" "--format" "html" "--single-file"] common-args))
                site-dir (.getPath (io/file out-dir "site"))
                dir-res (exec-bin (concat [bin-path "render" "--format" "html" "--out" site-dir] common-args))
                dir-chk (exec-bin (concat [bin-path "render" "--format" "html" "--out" site-dir "--check"] common-args))
                non-loopback-res (exec-bin (concat [bin-path "serve" "--bind" "0.0.0.0" "--port" "0"] common-args))]
            (doseq [[step r] [["render json" json-res]
                              ["render md" md-res]
                              ["render html --single-file" sf-res]
                              ["render html --out" dir-res]
                              ["render html --check" dir-chk]]]
              (assert-eq! (str "CLI " step " exit mismatch in " label " (err: " (:err r) ")")
                          (:expected_exit case-spec)
                          (:exit r)))
            (let [parsed-vm (json/parse-string (:out json-res) true)]
              (when (contains? case-spec :expected_total)
                (assert-eq! (str "CLI render json total mismatch in " label)
                            (:expected_total case-spec)
                            (get-in parsed-vm [:summary :total])))
              (when-let [exp-orig (:expected_origin case-spec)]
                (assert-eq! (str "CLI render json origin mismatch in " label)
                            exp-orig
                            (get-in parsed-vm [:summary :origin])))
              (when-let [exp-enf (:expected_enforcement case-spec)]
                (assert-eq! (str "CLI render json enforcement mismatch in " label)
                            exp-enf
                            (get-in parsed-vm [:summary :enforcement]))))
            (doseq [needle (:md_contains case-spec)]
              (when-not (string/includes? (:out md-res) needle)
                (throw (ex-info (str "CLI render md missing text in " label) {:needle needle}))))
            (when-not (and (string/includes? (:out sf-res) "<div id=\"citena-viewer-root\"></div>")
                           (string/includes? (:out sf-res) "<script id=\"citena-view-model\" type=\"application/json\">")
                           (string/includes? (:out sf-res) "tailwindcss"))
              (throw (ex-info (str "CLI render html --single-file missing viewer markers in " label) {})))
            (doseq [f ["index.html" "viewer.js" "viewer.css" "view-model.json"]]
              (when-not (.exists (io/file site-dir f))
                (throw (ex-info (str "CLI render html --out missing " f " in " label) {}))))
            (assert-eq! (str "CLI serve --bind 0.0.0.0 exit mismatch in " label)
                        2
                        (:exit non-loopback-res))
            (when-not (string/includes? (:err non-loopback-res) "serve/non-loopback-refused")
              (throw (ex-info (str "CLI serve --bind 0.0.0.0 missing error code in " label)
                              {:err (:err non-loopback-res)})))
            (run-serve-smoke-check! label
                                    bin-path
                                    (concat ["--port" "0" "--format" "json"] common-args)
                                    (:out json-res)))
          (finally
            (delete-tree! out-dir))))

      nil)))

(defn -main
  "Standalone CLI conformance entrypoint: `--bin <path> [--fixtures <dir>]`."
  [& args]
  (let [opts (loop [rem args
                    acc {:fixtures default-fixtures-dir}]
               (cond
                 (empty? rem) acc
                 (= "--bin" (first rem)) (recur (drop 2 rem) (assoc acc :bin (second rem)))
                 (= "--fixtures" (first rem)) (recur (drop 2 rem) (assoc acc :fixtures (second rem)))
                 :else (throw (ex-info (str "Unknown argument: " (first rem)) {:args args}))))]
    (when (string/blank? (:bin opts))
      (binding [*out* *err*]
        (println "Usage: clojure -Sdeps '{:paths [\"src\" \"resources\" \"test\"]}' -M -m citena.conformance-test --bin <path> [--fixtures <dir>]"))
      (System/exit 2))
    (let [dirs (discover-fixture-dirs (:fixtures opts))
          cli-dirs (filterv #(= "both" (:mode (read-case %))) dirs)]
      (when (empty? cli-dirs)
        (binding [*out* *err*]
          (println "No CLI conformance fixtures found under" (:fixtures opts)))
        (System/exit 2))
      (doseq [dir cli-dirs]
        (run-cli-fixture! (:bin opts) dir))
      (println (str "CLI conformance OK (" (count cli-dirs) " fixtures)"))
      (shutdown-agents))))
