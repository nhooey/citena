(ns citena.schema-test
  (:require
   [cheshire.core :as json]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.yaml :as yaml]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop])
  (:import
   (com.networknt.schema InputFormat SchemaRegistry SpecificationVersion)))

(def ^:private sha-a
  (str "sha256:" (apply str (repeat 64 "a"))))

(def ^:private sha-b
  (str "sha256:" (apply str (repeat 64 "b"))))

(def ^:private sha-c
  (str "sha256:" (apply str (repeat 64 "c"))))

(def ^:private sha-d
  (str "sha256:" (apply str (repeat 64 "d"))))

(defn- validate-draft-2020-12
  [schema-json instance-json]
  (let [registry (SchemaRegistry/withDefaultDialect SpecificationVersion/DRAFT_2020_12)
        compiled (.getSchema registry ^String schema-json InputFormat/JSON)]
    (.validate compiled ^String instance-json InputFormat/JSON)))

(defn- yaml-fixture->json
  [filename]
  (let [raw (slurp (io/file "test/fixtures/schemas" filename) :encoding "UTF-8")
        parsed (yaml/parse-string raw)]
    (is (result/ok? parsed) (str filename " should parse as valid YAML 1.2"))
    (json/generate-string (:value parsed))))

(deftest witness-variants-and-closed-maps-test
  (let [variants [{:witness_id "w-vcs"
                   :kind :vcs_file
                   :work_id "wk-1"
                   :vcs "git"
                   :repo "https://example.org/org/repo.git"
                   :rev "0123456789abcdef"
                   :path "README.md"}
                  {:witness_id "w-vcs-jj"
                   :kind :vcs_file
                   :vcs "jj"
                   :rev "klyqmpuxvwz"
                   :path "docs/design.md"}
                  {:witness_id "w-vcs-svn"
                   :kind :vcs_file
                   :vcs "svn"
                   :rev "12345"
                   :path "trunk/README.md"}
                  {:witness_id "w-disc-msg"
                   :kind :discussion
                   :message_id "<20260401.abc@lists.example.org>"}
                  {:witness_id "w-disc-repo"
                   :kind :discussion
                   :provider "github_issue"
                   :repo "example/repo"
                   :number 42}
                  {:witness_id "w-cr-id"
                   :kind :change_request
                   :change_id "I0123456789abcdef"}
                  {:witness_id "w-cr-repo"
                   :kind :change_request
                   :provider "github_pr"
                   :repo "example/repo"
                   :number 99
                   :comment_id 1001
                   :head_rev "klyqmpuxvwz"}
                  {:witness_id "w-ci"
                   :kind :ci_run
                   :run_id 500
                   :locators ["https://ci.example.org/runs/500"]}
                  {:witness_id "w-web"
                   :kind :web_doc
                   :url "https://example.org/doc"
                   :version_url "https://archive.example.org/doc"
                   :locators ["https://mirror.example.org/doc"]
                   :version_date "2026-04-01"}
                  {:witness_id "w-local"
                   :kind :local_file
                   :path "notes/local.md"}
                  {:witness_id "w-cli"
                   :kind :local_cli
                   :command ["git" "--version"]
                   :observed_at "2026-04-01T12:00:00Z"}
                  {:witness_id "w-exp"
                   :kind :experiment
                   :experiment_id "exp-01"
                   :observed_at "2026-04-01T12:00:00Z"
                   :artifact_hashes {"log.txt" sha-a}
                   :details {:trials 5}}
                  {:witness_id "w-bib"
                   :kind :bibliographic
                   :title "Example Book"
                   :year 2025
                   :isbn "978-0-00-000000-0"
                   :locators ["https://doi.org/10.1000/example"]}
                  {:witness_id "w-ext"
                   :kind :external
                   :provider "custom_tracker"
                   :id "ISSUE-7"
                   :fields {:team "core"}
                   :locators ["https://tracker.example.org/ISSUE-7"]}]]
    (testing "accepts all domain witness variants including repo-optional vcs_file and external"
      (doseq [w variants]
        (is (result/ok? (schema/validate :citena/Witness w))
            (pr-str w))))

    (testing "rejects invalid VcsRev tokens with whitespace or control chars"
      (doseq [bad-rev ["" "abc def" "abc\ndef" "abc\tdef"]]
        (is (result/err? (schema/validate :citena/VcsRev bad-rev)) (pr-str bad-rev))))

    (testing "enforces flexible global identity invariants on discussion and change_request"
      (is (= :schema/missing-discussion-identity
             (-> (schema/validate :citena/Witness {:kind :discussion :repo "example/repo"})
                 :errors first :code)))
      (is (= :schema/missing-change-request-identity
             (-> (schema/validate :citena/Witness {:kind :change_request :number 99})
                 :errors first :code))))

    (testing "rejects legacy transport cache fields (etag, last_modified, api_url, retrieved_at) on committed witnesses"
      (is (result/err? (schema/validate :citena/WebDocWitness {:kind :web_doc :url "https://example.org" :etag "\"v1\""})))
      (is (result/err? (schema/validate :citena/WebDocWitness {:kind :web_doc :url "https://example.org" :last_modified "Tue, 01 Apr 2026 12:00:00 GMT"})))
      (is (result/err? (schema/validate :citena/WebDocWitness {:kind :web_doc :url "https://example.org" :retrieved_at "2026-04-01T12:00:00Z"})))
      (is (result/err? (schema/validate :citena/DiscussionWitness {:kind :discussion :repo "org/r" :number 1 :api_url "https://api.example.org/1"})))
      (is (result/err? (schema/validate :citena/DiscussionWitness {:kind :discussion :repo "org/r" :number 1 :etag "\"v1\""}))))

    (testing "rejects unknown keys and unknown witness kinds"
      (is (result/err? (schema/validate :citena/Witness
                                        (assoc (first variants) :extra true))))
      (is (result/err? (schema/validate :citena/Witness
                                        {:witness_id "w-bad" :kind :unknown}))))))

(deftest build-witness-schemas-programmatic-extension-test
  (let [custom-defs (schema/build-witness-schemas
                     {:ns "custom"
                      :witness-ref :custom/Witness
                      :extra-common-entries [[:custom_tag {:optional true} :string]]
                      :extra-kind-entries {:vcs_file [[:branch_hint {:optional true} :string]]}
                      :extra-branches [[:dataset [:map {:closed true}
                                                  [:kind [:= :dataset]]
                                                  [:dataset_id [:string {:min 1}]]]]]})
        reg (schema/extend-registry custom-defs)]
    (is (result/ok? (schema/validate :custom/Witness
                                     {:kind :vcs_file
                                      :rev "klyqmpuxvwz"
                                      :path "README.md"
                                      :branch_hint "main"
                                      :custom_tag "verified"}
                                     {:registry reg})))
    (is (result/ok? (schema/validate :custom/Witness
                                     {:kind :dataset :dataset_id "ds-001"}
                                     {:registry reg})))
    (is (result/err? (schema/validate :custom/Witness
                                      {:kind :dataset :dataset_id ""}
                                      {:registry reg})))))

(deftest container-and-anchor-invariants-test
  (let [structural-anchor {:source_id "src-1"
                           :path "docs/guide.md"
                           :container {:kind :heading_section
                                       :heading_path ["Overview" "Goals"]}
                           :span {:exact "quoted text"
                                  :match_mode :raw_markdown}
                           :hashes {:file_sha256 sha-a
                                    :container_exact_sha256 sha-b
                                    :container_norm_sha256 sha-c
                                    :quote_sha256 sha-d}}
        whole-file-anchor {:source_id "src-2"
                           :path "config/app.toml"
                           :span {:startSelector {:exact "[section]"}
                                  :endSelector {:exact "flag = true"}
                                  :match_mode :raw_markdown}
                           :hashes {:file_sha256 sha-a
                                    :quote_sha256 sha-d}}
        json-pointer-container {:kind :json_pointer
                                :pointer "/capabilities/hooks"}]
    (testing "accepts structural, json_pointer, and whole-file anchors"
      (is (result/ok? (schema/validate :citena/Anchor structural-anchor)))
      (is (result/ok? (schema/validate :citena/Anchor whole-file-anchor)))
      (is (result/ok? (schema/validate :citena/Container json-pointer-container))))

    (testing "rejects line_range on anchors and containers"
      (is (result/err? (schema/validate :citena/Anchor
                                        (assoc whole-file-anchor :line_range [1 5]))))
      (is (result/err? (schema/validate :citena/Container
                                        {:kind :line_range :start 1 :end 5}))))

    (testing "enforces container hash pairing invariant on self-contained records"
      (is (= :schema/incomplete-container-hashes
             (-> (schema/validate :citena/Anchor
                                  (update structural-anchor :hashes dissoc :container_norm_sha256))
                 :errors first :code)))
      (is (= :schema/missing-container-hashes
             (-> (schema/validate :citena/Anchor
                                  (update structural-anchor :hashes dissoc :container_exact_sha256 :container_norm_sha256))
                 :errors first :code)))
      (is (= :schema/incomplete-container-hashes
             (-> (schema/validate :citena/Anchor
                                  (assoc-in whole-file-anchor [:hashes :container_exact_sha256] sha-b))
                 :errors first :code)))
      (is (= :schema/unexpected-container-hashes
             (-> (schema/validate :citena/Anchor
                                  (update whole-file-anchor :hashes assoc
                                          :container_exact_sha256 sha-b
                                          :container_norm_sha256 sha-c))
                 :errors first :code))))

    (testing "enforces co-presence on AnchorHashes and self-contained SourceEntry/SourcesCatalog"
      (is (= :schema/incomplete-container-hashes
             (-> (schema/validate :citena/AnchorHashes
                                  {:file_sha256 sha-a
                                   :container_exact_sha256 sha-b
                                   :quote_sha256 sha-d})
                 :errors first :code)))
      (let [entry-with-container {:witness {:witness_id "w-1" :kind :local_file :path "a.md"}
                                  :container {:kind :heading_section :heading_path ["Intro"]}
                                  :hashes {:file_sha256 sha-a :quote_sha256 sha-d}}
            entry-whole-file-bad {:witness {:witness_id "w-2" :kind :local_file :path "b.md"}
                                  :hashes {:file_sha256 sha-a
                                           :container_exact_sha256 sha-b
                                           :container_norm_sha256 sha-c
                                           :quote_sha256 sha-d}}]
        (is (= :schema/missing-container-hashes
               (-> (schema/validate :citena/SourceEntry entry-with-container)
                   :errors first :code)))
        (is (= :schema/unexpected-container-hashes
               (-> (schema/validate :citena/SourceEntry entry-whole-file-bad)
                   :errors first :code)))
        (is (= [:sources "src-bad" :hashes]
               (-> (schema/validate :citena/SourcesCatalog
                                    {:schema_version 1
                                     :sources {"src-bad" entry-with-container}})
                   :errors first :path)))))

    (testing "allows sparse overlay Citation inheriting container while enforcing co-presence"
      (let [overlay-citation {:source_id "src-1"
                              :mode :cite
                              :span {:exact "quoted" :match_mode :raw_markdown}
                              :hashes {:file_sha256 sha-a
                                       :container_exact_sha256 sha-b
                                       :container_norm_sha256 sha-c
                                       :quote_sha256 sha-d}}
            incomplete-overlay (update overlay-citation :hashes dissoc :container_norm_sha256)
            container-no-hashes {:source_id "src-1"
                                 :mode :cite
                                 :container {:kind :heading_section :heading_path ["Intro"]}
                                 :hashes {:file_sha256 sha-a :quote_sha256 sha-d}}]
        (is (result/ok? (schema/validate :citena/Citation overlay-citation)))
        (is (result/ok? (schema/validate :citena/CitationsManifest
                                         {:schema_version 1
                                          :verification_status :verified
                                          :citations [overlay-citation]})))
        (is (= :schema/incomplete-container-hashes
               (-> (schema/validate :citena/Citation incomplete-overlay)
                   :errors first :code)))
        (is (= :schema/missing-container-hashes
               (-> (schema/validate :citena/Citation container-no-hashes)
                   :errors first :code)))
        (is (= [:citations 0 :hashes]
               (-> (schema/validate :citena/CitationsManifest
                                    {:schema_version 1
                                     :citations [container-no-hashes]})
                   :errors first :path)))))

    (testing "extracts per-field error paths from Malli explanations"
      (let [res (schema/validate :citena/Ledger
                                 {:schema_version 1
                                  :entries [{:observed_at "2026-04-01"
                                             :outcome :maybe
                                             :artifact_hashes {"a.md" sha-a}}]})]
        (is (result/err? res))
        (is (= [:entries 0 :outcome] (-> res :errors first :path)))))))

(deftest extensible-registry-seam-test
  (let [ext (schema/extend-registry
             {:client/CustomDetail [:map {:closed true}
                                    [:trial_count [:int {:min 1}]]
                                    [:label [:string {:min 1}]]]})]
    (is (result/ok? (schema/validate :client/CustomDetail
                                     {:trial_count 3 :label "baseline"}
                                     {:registry ext})))
    (is (result/err? (schema/validate :client/CustomDetail
                                      {:trial_count 0 :label "baseline"}
                                      {:registry ext})))))

(deftest exported-json-schemas-draft-2020-12-test
  (let [exported (schema/export-json-schemas)]
    (testing "exports canonical schema names with Draft 2020-12 and zero remote $id"
      (is (= ["citations.schema.json" "config.schema.json" "defs.schema.json"
              "drift-report.schema.json" "ir.schema.json" "ledger.schema.json"
              "normalizer.schema.json" "policy.schema.json" "provenance.schema.json"
              "routes.schema.json" "snapshot-check.schema.json" "sources.schema.json"
              "thread-snapshot.schema.json" "verify-report.schema.json"
              "view-model.schema.json" "watch-lock.schema.json" "watch.schema.json"]
             (vec (keys exported))))
      (doseq [[filename content] exported]
        (let [parsed (json/parse-string content)]
          (is (string/ends-with? content "\n") filename)
          (is (= "https://json-schema.org/draft/2020-12/schema"
                 (get parsed "$schema"))
              filename)
          (is (not (contains? parsed "definitions")) filename)
          (is (nil? (re-find #"\"\$id\"\s*:\s*\"https?://" content)) filename))))

    (testing "defs.schema.json publishes all reusable citena.* definitions offline"
      (let [defs-doc (json/parse-string (get exported "defs.schema.json"))
            defs-map (get defs-doc "$defs")]
        (is (= "urn:citena:schema:defs" (get defs-doc "$id")))
        (doseq [expected-def ["citena.Citation" "citena.Config" "citena.Reasons"
                              "citena.ReleaseRange" "citena.ObservationEntry"
                              "citena.OutputScope" "citena.ColumnsOutputScope"
                              "citena.JsonPointerContainer" "citena.BorderSectionOutputScope"
                              "citena.AnchorHashes" "citena.AncestryStatus"
                              "citena.BareArchiveDirStore" "citena.StructuredStoreEntry"
                              "citena.ThreadComment" "citena.ThreadSnapshot"
                              "citena.VerifyReport" "citena.ViewModel"
                              "citena.PinCiteCard"
                              "citena.NormalizerRequest" "citena.NormalizerEnvelope"
                              "citena.NormalizerMetadata" "citena.NormalizerOutput"]]
          (is (contains? defs-map expected-def) expected-def))
        (is (= {"key_column" ["row_key"] "row_key" ["key_column"]}
               (get-in defs-map ["citena.ColumnsOutputScope" "dependentRequired"])))))

    (testing "validates standalone valid and invalid YAML fixtures via Draft 2020-12 validator"
      (let [fixtures-dir (io/file "test/fixtures/schemas")
            all-fixture-names (sort (map #(.getName ^java.io.File %) (.listFiles fixtures-dir)))]
        (doseq [base ["citations" "config" "drift-report" "ir" "ledger" "normalizer"
                      "policy" "provenance" "routes" "snapshot-check" "sources"
                      "thread-snapshot" "verify-report" "view-model" "watch"]]
          (let [schema-str (get exported (str base ".schema.json"))
                valid-str (yaml-fixture->json (str base ".valid.yaml"))
                invalid-prefix (str base ".invalid")
                invalid-files (filterv #(and (string/starts-with? % invalid-prefix)
                                             (string/ends-with? % ".yaml"))
                                       all-fixture-names)]
            (is (empty? (validate-draft-2020-12 schema-str valid-str))
                (str base ".valid.yaml should pass"))
            (is (seq invalid-files)
                (str "expected at least one invalid fixture for " base))
            (doseq [invalid-name invalid-files]
              (is (seq (validate-draft-2020-12 schema-str (yaml-fixture->json invalid-name)))
                  (str invalid-name " should fail")))))))

    (testing "validates shipped resources/citena/defaults.yaml against config.schema.json"
      (let [defaults-raw (slurp (io/resource "citena/defaults.yaml") :encoding "UTF-8")
            parsed (yaml/parse-string defaults-raw)
            config-schema-str (get exported "config.schema.json")]
        (is (result/ok? parsed))
        (is (empty? (validate-draft-2020-12
                     config-schema-str
                     (json/generate-string (:value parsed)))))))

    (testing "validates shipped resources/citena/routes.yaml and extra negative fragment/thread-snapshot fixtures"
      (let [routes-raw (slurp (io/resource "citena/routes.yaml") :encoding "UTF-8")
            parsed-routes (yaml/parse-string routes-raw)
            routes-schema-str (get exported "routes.schema.json")
            ts-schema-str (get exported "thread-snapshot.schema.json")]
        (is (result/ok? parsed-routes))
        (is (empty? (validate-draft-2020-12
                     routes-schema-str
                     (json/generate-string (:value parsed-routes)))))
        (is (seq (validate-draft-2020-12
                  routes-schema-str
                  (yaml-fixture->json "routes.invalid-fragment.yaml"))))
        (is (seq (validate-draft-2020-12
                  ts-schema-str
                  (yaml-fixture->json "thread-snapshot.invalid-volatile-fields.yaml"))))))

    (testing "enforces AnchorHashes dependentRequired in exported Draft 2020-12 schemas"
      (let [citations-schema-str (get exported "citations.schema.json")
            citations-schema (json/parse-string citations-schema-str)
            bad-overlay (json/generate-string
                         {:schema_version 1
                          :citations [{:source_id "src-1"
                                       :mode "cite"
                                       :hashes {:file_sha256 sha-a
                                                :container_exact_sha256 sha-b
                                                :quote_sha256 sha-d}}]})]
        (is (= {"container_exact_sha256" ["container_norm_sha256"]
                "container_norm_sha256" ["container_exact_sha256"]}
               (get-in citations-schema ["$defs" "citena.AnchorHashes" "dependentRequired"])))
        (is (seq (validate-draft-2020-12 citations-schema-str bad-overlay)))))))

(deftest export-recursive-and-leaf-schemas-test
  (let [ext (schema/extend-registry
             {:client/Tree [:map {:closed true}
                            [:label :string]
                            [:children [:vector [:ref :client/Tree]]]]
              :client/MutA [:map {:closed true}
                            [:name :string]
                            [:b {:optional true} [:ref :client/MutB]]]
              :client/MutB [:map {:closed true}
                            [:a {:optional true} [:ref :client/MutA]]]
              :client/Leaf [:string {:min 1}]})
        exported (schema/export-json-schemas {:registry ext
                                              :exports {"tree" :client/Tree
                                                        "mut-a" :client/MutA
                                                        "leaf" :client/Leaf}})
        tree-doc (json/parse-string (get exported "tree.schema.json"))
        mut-a-doc (json/parse-string (get exported "mut-a.schema.json"))
        leaf-doc (json/parse-string (get exported "leaf.schema.json"))]
    (testing "preserves self-referential $ref target without dangling definitions"
      (is (= "#/$defs/client.Tree" (get tree-doc "$ref")))
      (is (contains? (get tree-doc "$defs") "client.Tree")))
    (testing "preserves mutually recursive A -> B -> A $ref target without dangling definitions"
      (is (= "#/$defs/client.MutA" (get mut-a-doc "$ref")))
      (is (contains? (get mut-a-doc "$defs") "client.MutA"))
      (is (contains? (get mut-a-doc "$defs") "client.MutB"))
      (is (empty? (validate-draft-2020-12
                   (get exported "mut-a.schema.json")
                   (json/generate-string {:name "root" :b {:a {:name "nested"}}})))))
    (testing "omits empty $defs on leaf schemas"
      (is (not (contains? leaf-doc "$defs"))))))

(deftest watch-schema-and-decode-test
  (testing "requires closed WatchDocument wrapper {:schema_version 1 :watch [...]} and rejects bare vectors or unknown/misspelled keys"
    (let [entry {"source_id" "policy"
                 "patterns" ["docs/**/*.md"]
                 "pinned_paths" ["docs/a.md"]
                 "pinned_hashes" {"docs/a.md" sha-a}}
          seq-decoded (schema/decode :citena/WatchDocument [entry])
          map-decoded (schema/decode :citena/WatchDocument {"schema_version" 1 "watch" [entry]})
          extra-sibling (schema/decode :citena/WatchDocument {"schema_version" 1 "watch" [entry] "extra" true})
          misspelled (schema/decode :citena/WatchDocument {"schema_version" 1 "watch" [{"source" "policy" "pattern" ["docs/*.md"]}]})
          empty-patterns (schema/decode :citena/WatchDocument {"schema_version" 1 "watch" [{"source_id" "policy" "patterns" []}]})]
      (is (result/err? (schema/validate :citena/WatchDocument seq-decoded)))
      (is (result/ok? (schema/validate :citena/WatchDocument map-decoded)))
      (is (= {"docs/a.md" sha-a} (get-in map-decoded [:watch 0 :pinned_hashes])))
      (is (result/err? (schema/validate :citena/WatchDocument extra-sibling)))
      (is (result/err? (schema/validate :citena/WatchDocument misspelled)))
      (is (result/err? (schema/validate :citena/WatchDocument empty-patterns)))))

  (testing "rejects duplicate watch entry ids in WatchDocument"
    (let [dup (schema/decode :citena/WatchDocument
                             {"schema_version" 1
                              "watch" [{"id" "w-1" "kind" "vcs_refs" "source_id" "r1"}
                                       {"id" "w-1" "kind" "thread" "source_id" "t1"}]})
          res (schema/validate :citena/WatchDocument dup)]
      (is (result/err? res))
      (is (= :schema/duplicate-watch-id (-> res :errors first :code)))))

  (testing "schema/decode coerces enums, :multi dispatch, open maps, and preserves :map-of string keys"
    (let [raw-sources {"schema_version" 1
                       "works" {:wk1 {"work_id" "wk1"
                                      "title" "Spec"
                                      "identifiers" {:doi "10.1000/test"}}}
                       "sources" {:s1 {"witness" {"witness_id" "w1"
                                                  "kind" "experiment"
                                                  "visibility" "public"
                                                  "experiment_id" "exp-1"
                                                  "observed_at" "2026-04-01"
                                                  "artifact_hashes" {:out sha-a}
                                                  "details" {"nested" {"runs" 3}}}
                                       "span" {"startSelector" {"exact" "a"}
                                               "endSelector" {"exact" "b"}
                                               "match_mode" "raw_markdown"}
                                       "hashes" {"file_sha256" sha-a "quote_sha256" sha-b}}}}
          decoded (schema/decode :citena/SourcesCatalog raw-sources)
          bad-type (schema/decode :citena/Work {"work_id" 123 "title" "Bad"})]
      (is (result/ok? (schema/validate :citena/SourcesCatalog decoded)))
      (is (= :experiment (get-in decoded [:sources "s1" :witness :kind])))
      (is (= :public (get-in decoded [:sources "s1" :witness :visibility])))
      (is (= {"out" sha-a} (get-in decoded [:sources "s1" :witness :artifact_hashes])))
      (is (= {:nested {:runs 3}} (get-in decoded [:sources "s1" :witness :details])))
      (is (= :raw_markdown (get-in decoded [:sources "s1" :span :match_mode])))
      (is (= {"doi" "10.1000/test"} (get-in decoded [:works "wk1" :identifiers])))
      (is (result/err? (schema/validate :citena/Work bad-type)))))

  (testing "schema/decode handles missing, nil, integer, unknown :kind and non-map :multi inputs without throwing"
    (doseq [bad-witness [{}
                         {"witness_id" "w1"}
                         {"witness_id" "w1" "kind" nil}
                         {"witness_id" "w1" "kind" 42}
                         {"witness_id" "w1" "kind" "unknown_kind"}
                         "not-a-map"
                         ["also-not-a-map"]
                         nil]]
      (let [decoded (schema/decode :citena/Witness bad-witness)]
        (is (result/err? (schema/validate :citena/Witness decoded)) (pr-str bad-witness))))))

(defspec sha256-pattern-accepts-64-lowercase-hex 50
  (prop/for-all [chars (gen/vector (gen/elements (seq "0123456789abcdef")) 64)]
                (result/ok? (schema/validate :citena/Sha256 (str "sha256:" (apply str chars))))))

(defspec verification-statuses-are-closed 20
  (prop/for-all [status (gen/elements [:verified :partial :unverified :unsupported])]
                (result/ok? (schema/validate :citena/VerificationStatus status))))

(deftest registry-ergonomics-schema-extensions-test
  (testing "WebDocWitness accepts optional url, version_url, locators, and version_date, rejects legacy archive_url, accessed_at, transport cache fields, and snapshot_sha256"
    (let [ok-w {:witness_id "w-web"
                :kind :web_doc
                :locators ["https://example.org/doc"]
                :version_url "https://archive.example.org/doc"
                :version_date "2026-04-01"}]
      (is (result/ok? (schema/validate :citena/WebDocWitness ok-w)))
      (is (result/err? (schema/validate :citena/WebDocWitness (assoc ok-w :archive_url "https://archive.example.org/doc"))))
      (is (result/err? (schema/validate :citena/WebDocWitness (assoc ok-w :accessed_at "2026-04-01"))))
      (is (result/err? (schema/validate :citena/WebDocWitness (assoc ok-w :snapshot_sha256 sha-a))))
      (is (result/err? (schema/validate :citena/WebDocWitness (assoc ok-w :etag "\"abc-123\""))))
      (is (result/err? (schema/validate :citena/WebDocWitness (assoc ok-w :last_modified "Tue, 01 Apr 2026 12:00:00 GMT"))))
      (is (result/err? (schema/validate :citena/WebDocWitness (assoc ok-w :retrieved_at "2026-04-01T12:00:00Z"))))))

  (testing "LocalCliWitness accepts optional stderr_sha256, rejects legacy snapshot_sha256 and bad digests"
    (let [ok-w {:witness_id "w-cli"
                :kind :local_cli
                :command ["tool" "--version"]
                :stderr_sha256 sha-b}]
      (is (result/ok? (schema/validate :citena/LocalCliWitness ok-w)))
      (is (result/err? (schema/validate :citena/LocalCliWitness (assoc ok-w :snapshot_sha256 sha-a))))
      (is (result/err? (schema/validate :citena/LocalCliWitness (assoc ok-w :stderr_sha256 "sha256:short"))))))

  (testing "SourceEntry.snapshot validates path containment, digest, mode, excerpt, and rejects traversal"
    (let [ok-snap {:path "web-doc/spec.md"
                   :sha256 sha-a
                   :mode :verbatim}]
      (is (result/ok? (schema/validate :citena/SnapshotDescriptor ok-snap)))
      (is (result/ok? (schema/validate :citena/SnapshotDescriptor {:sha256 sha-a})))
      (is (result/ok? (schema/validate :citena/SnapshotDescriptor
                                       {:sha256 sha-a
                                        :mode :excerpt
                                        :excerpt {:lines [1 10]}
                                        :upstream_sha256 sha-b})))
      (is (result/ok? (schema/validate :citena/SnapshotDescriptor
                                       {:sha256 sha-a
                                        :mode :excerpt
                                        :excerpt {:container {:kind :heading_section
                                                              :heading_path ["overview"]}}
                                        :upstream_sha256 sha-b})))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor {:sha256 sha-a :mode :excerpt})))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor {:sha256 sha-a :mode :verbatim :excerpt {:lines [1 2]}})))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor {:sha256 sha-a :mode :excerpt :excerpt {:lines [5 2]}})))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor (assoc ok-snap :sha256 "not-a-sha"))))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor (assoc ok-snap :path "../escape.md"))))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor (assoc ok-snap :path "/etc/passwd"))))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor (assoc ok-snap :path "a/../b.md"))))
      (is (result/err? (schema/validate :citena/SnapshotDescriptor (assoc ok-snap :extra true))))))

  (testing "DriftStatus, DriftReason, DriftSummary, and Mode include PR 1 extensions"
    (is (result/ok? (schema/validate :citena/DriftStatus :unanchored)))
    (doseq [r [:no_local_snapshot :unanchored_witness :snapshot_mismatch]]
      (is (result/ok? (schema/validate :citena/DriftReason r))))
    (is (result/ok? (schema/validate :citena/Mode :absence)))
    (is (result/err? (schema/validate :citena/Mode :unknown_mode)))
    (is (result/ok? (schema/validate :citena/DriftSummary
                                     {:total 1 :fresh 0 :suppressed_outer_churn 0
                                      :ambient_update 0 :context_drift 0
                                      :quote_drift 0 :unanchored 1 :failed 0 :rejected_alerts 0
                                      :watch_gaps 0})))
    (is (result/err? (schema/validate :citena/DriftSummary
                                      {:total 1 :fresh 1 :suppressed_outer_churn 0
                                       :ambient_update 0 :context_drift 0
                                       :quote_drift 0 :failed 0 :rejected_alerts 0
                                       :watch_gaps 0})))))

(deftest output-scope-schema-and-decode-test
  (testing "accepts valid columns and border_section output scopes and decodes YAML strings"
    (let [raw-cols {"kind" "columns"
                    "delimiter" "whitespace"
                    "header_row" true
                    "columns" ["feature" "stage"]
                    "key_column" "feature"
                    "row_key" "shell_tool"
                    "join" "tab"}
          raw-csv {"kind" "columns"
                   "delimiter" ","
                   "columns" [1 2]}
          raw-border {"kind" "border_section"
                      "start" "Flags:"
                      "end" "Examples:"
                      "occurrence" 1}
          dec-cols (schema/decode :citena/OutputScope raw-cols)
          dec-csv (schema/decode :citena/OutputScope raw-csv)
          dec-border (schema/decode :citena/OutputScope raw-border)]
      (is (result/ok? (schema/validate :citena/OutputScope dec-cols)))
      (is (= :columns (:kind dec-cols)))
      (is (= :whitespace (:delimiter dec-cols)))
      (is (= :tab (:join dec-cols)))
      (is (result/ok? (schema/validate :citena/OutputScope dec-csv)))
      (is (= "," (:delimiter dec-csv)))
      (is (result/ok? (schema/validate :citena/OutputScope dec-border)))))

  (testing "rejects malformed output_scope variants, json_pointer output_scope, bad delimiters, and incomplete row filters"
    (is (result/err? (schema/validate :citena/OutputScope
                                      {:kind :columns :delimiter "::" :columns [1]})))
    (is (= :schema/incomplete-row-filter
           (-> (schema/validate :citena/OutputScope
                                {:kind :columns :delimiter :whitespace :columns [1] :row_key "x"})
               :errors first :code)))
    (is (= :schema/missing-header-row
           (-> (schema/validate :citena/OutputScope
                                {:kind :columns :delimiter :whitespace :columns ["feature"]})
               :errors first :code)))
    (is (result/err? (schema/validate :citena/OutputScope
                                      {:kind :json_pointer :pointer "/a"})))
    (is (result/err? (schema/validate :citena/OutputScope
                                      {:kind :border_section :start "" :end "end"})))
    (is (result/err? (schema/validate :citena/OutputScope
                                      {:kind :regex :pattern ".*"})))))

(deftest offline-schema-bundling-test
  (let [composite-template (:value (yaml/parse-string
                                    (slurp (io/file "test/fixtures/schemas/composite.template.yaml")
                                           :encoding "UTF-8")))
        allof-template (:value (yaml/parse-string
                                (slurp (io/file "test/fixtures/schemas/composite-allof.template.yaml")
                                       :encoding "UTF-8")))
        bundled-res (schema/bundle-schema composite-template)
        allof-res (schema/bundle-schema allof-template {:closure-mode :unevaluated-properties})
        closed-allof-res (schema/bundle-schema allof-template {:closure-mode :additional-properties})]

    (testing "bundles composite consumer schema referencing Citation, Reasons, ReleaseRange, and ObservationEntry deterministically"
      (is (result/ok? bundled-res) (pr-str bundled-res))
      (let [{:keys [schema json]} (:value bundled-res)
            defs (get schema "$defs")
            re-bundled (schema/bundle-schema schema)]
        (is (= "https://json-schema.org/draft/2020-12/schema" (get schema "$schema")))
        (is (string/ends-with? json "\n"))
        (is (not (string/includes? json "/nix/store")))
        (is (nil? (re-find #"\"\$id\"\s*:\s*\"https?://" json)))
        (is (nil? (re-find #"\"\$ref\"\s*:\s*\"https?://" json)))
        (is (not (string/includes? json "urn:citena:schema:")))
        (doseq [d ["CapabilityRecord" "citena.Citation" "citena.Reasons" "citena.Reason"
                   "citena.Audience" "citena.ReleaseRange" "citena.ObservationEntry"
                   "citena.Outcome" "citena.AnchorHashes" "citena.OutputScope"]]
          (is (contains? defs d) d))
        ;; Byte-for-byte determinism and idempotency.
        (is (= json (:json (:value (schema/bundle-schema composite-template)))))
        (is (result/ok? re-bundled))
        (is (= json (:json (:value re-bundled))))
        ;; Validates valid and invalid YAML 1.2 fixtures via networknt Draft 2020-12 validator.
        (is (empty? (validate-draft-2020-12 json (yaml-fixture->json "composite.valid.yaml"))))
        (is (seq (validate-draft-2020-12 json (yaml-fixture->json "composite.invalid.yaml"))))))

    (testing "supports --open-allof (:unevaluated-properties) extension while keeping standalone schemas strictly closed"
      (is (result/ok? allof-res) (pr-str allof-res))
      (is (result/ok? closed-allof-res) (pr-str closed-allof-res))
      (let [{:keys [schema json]} (:value allof-res)
            closed-json (:json (:value closed-allof-res))
            valid-inst (yaml-fixture->json "composite-allof.valid.yaml")
            invalid-inst (yaml-fixture->json "composite-allof.invalid.yaml")]
        (is (false? (get schema "unevaluatedProperties")))
        (is (not (contains? (get-in schema ["$defs" "citena.Citation"]) "additionalProperties")))
        ;; Nested citena.ReleaseRange remains strictly additionalProperties: false.
        (is (false? (get-in schema ["$defs" "citena.ReleaseRange" "additionalProperties"])))
        (is (empty? (validate-draft-2020-12 json valid-inst)))
        (is (seq (validate-draft-2020-12 json invalid-inst)))
        ;; Without :unevaluated-properties, additionalProperties: false on citena.Citation rejects harness_id.
        (is (seq (validate-draft-2020-12 closed-json valid-inst)))))

    (testing "keeps property-level $ref closed when the same def is used both in allOf and as a property under :unevaluated-properties"
      (let [dual-template {"$schema" "https://json-schema.org/draft/2020-12/schema"
                           "type" "object"
                           "allOf" [{"$ref" "urn:citena:schema:defs#/$defs/citena.ReleaseRange"}]
                           "properties" {"extra_tag" {"type" "string"}
                                         "strict_nested" {"$ref" "urn:citena:schema:defs#/$defs/citena.ReleaseRange"}}}
            dual-res (schema/bundle-schema dual-template {:closure-mode :unevaluated-properties})]
        (is (result/ok? dual-res) (pr-str dual-res))
        (let [dual-json (:json (:value dual-res))]
          (is (empty? (validate-draft-2020-12
                       dual-json
                       (json/generate-string {:since "1.0" :extra_tag "ok" :strict_nested {:since "1.0"}}))))
          (is (seq (validate-draft-2020-12
                    dual-json
                    (json/generate-string {:since "1.0" :extra_tag "ok" :strict_nested {:since "1.0" :extra_tag "forbidden"}})))))))

    (testing "supports --open-allof extension of citena.* unions both standalone and shared with closed property $refs"
      (let [standalone-union {"$schema" "https://json-schema.org/draft/2020-12/schema"
                              "$id" "urn:example:schema:extended-witness"
                              "type" "object"
                              "allOf" [{"$ref" "urn:citena:schema:defs#/$defs/citena.Witness"}]
                              "properties" {"domain_tag" {"type" "string" "minLength" 1}}
                              "required" ["domain_tag"]}
            shared-union {"$schema" "https://json-schema.org/draft/2020-12/schema"
                          "$id" "urn:example:schema:shared-witness"
                          "type" "object"
                          "allOf" [{"$ref" "urn:citena:schema:defs#/$defs/citena.Witness"}]
                          "properties" {"domain_tag" {"type" "string" "minLength" 1}
                                        "strict_witness" {"$ref" "urn:citena:schema:defs#/$defs/citena.Witness"}}
                          "required" ["domain_tag"]}
            standalone-res (schema/bundle-schema standalone-union {:closure-mode :unevaluated-properties})
            shared-res (schema/bundle-schema shared-union {:closure-mode :unevaluated-properties})]
        (is (result/ok? standalone-res) (pr-str standalone-res))
        (is (result/ok? shared-res) (pr-str shared-res))
        (let [s-json (:json (:value standalone-res))
              sh-schema (:schema (:value shared-res))
              sh-json (:json (:value shared-res))
              valid-cli {:witness_id "w-1"
                         :kind "local_cli"
                         :command ["tool" "list"]
                         :attestation {:tier "local_claimed" :observed_at "2026-04-01T00:00:00Z"}
                         :domain_tag "custom"}]
          ;; Standalone union extension accepts extended witness, rejects unlisted root key, and keeps nested attestation closed.
          (is (empty? (validate-draft-2020-12 s-json (json/generate-string valid-cli))))
          (is (seq (validate-draft-2020-12 s-json (json/generate-string (assoc valid-cli :bogus true)))))
          (is (seq (validate-draft-2020-12
                    s-json
                    (json/generate-string (assoc-in valid-cli [:attestation :extra_att_key] true)))))
          ;; Shared union keeps citena.Witness and branches closed while opening citena.Witness.open for allOf.
          (is (contains? (get sh-schema "$defs") "citena.Witness.open"))
          (is (contains? (get sh-schema "$defs") "citena.LocalCliWitness.open"))
          (is (false? (get-in sh-schema ["$defs" "citena.LocalCliWitness" "additionalProperties"])))
          (is (not (contains? (get-in sh-schema ["$defs" "citena.LocalCliWitness.open"]) "additionalProperties")))
          (is (empty? (validate-draft-2020-12
                       sh-json
                       (json/generate-string
                        (assoc valid-cli :strict_witness {:witness_id "w-2" :kind "local_cli" :command ["git" "--version"]})))))
          (is (seq (validate-draft-2020-12
                    sh-json
                    (json/generate-string
                     (assoc valid-cli :strict_witness {:witness_id "w-2"
                                                       :kind "local_cli"
                                                       :command ["git" "--version"]
                                                       :domain_tag "forbidden-on-closed-prop"}))))))))

    (testing "allows user object properties literally named 'definitions' and rejects non-map '$defs'"
      (let [with-defs-prop {"$schema" "https://json-schema.org/draft/2020-12/schema"
                            "$id" "urn:example:schema:defs-prop"
                            "type" "object"
                            "additionalProperties" false
                            "properties" {"definitions" {"type" "array" "items" {"type" "string"}}
                                          "range" {"$ref" "urn:citena:schema:defs#/$defs/citena.ReleaseRange"}}}
            res (schema/bundle-schema with-defs-prop)
            bad-defs-vec (schema/bundle-schema {"type" "object" "$defs" ["not" "a" "map"]})
            bad-defs-str (schema/bundle-schema {"type" "object" "$defs" "not-a-map"})]
        (is (result/ok? res) (pr-str res))
        (is (empty? (validate-draft-2020-12
                     (:json (:value res))
                     (json/generate-string {:definitions ["term-a"] :range {:since "1.0"}}))))
        (is (= :schema/invalid-input (-> bad-defs-vec :errors first :code)))
        (is (= :schema/invalid-input (-> bad-defs-str :errors first :code)))))

    (testing "rejects unknown URNs, remote/relative/non-HTTP $id/$ref, /nix/store paths, legacy definitions, and $defs collisions"
      (is (= :schema/unknown-urn
             (-> (schema/bundle-schema {"type" "object"
                                        "properties" {"c" {"$ref" "urn:citena:schema:defs#/$defs/citena.DoesNotExist"}}})
                 :errors first :code)))
      (is (= :schema/unknown-urn
             (-> (schema/bundle-schema {"type" "object"
                                        "properties" {"c" {"$ref" "urn:citena:schema:watch#/$defs/citena.Citation"}}})
                 :errors first :code)))
      (is (= :schema/unknown-urn
             (-> (schema/bundle-schema {"type" "object"
                                        "properties" {"c" {"$ref" "urn:other:schema:foo"}}})
                 :errors first :code)))
      (doseq [bad-ref ["https://example.org/schema.json"
                       "http://example.org/schema.json"
                       "ftp://example.org/schema.json"
                       "file:///etc/schema.json"
                       "/nix/store/abc-schemas/citations.schema.json"
                       "./foo.json"
                       "../foo.json"
                       "defs.schema.json#/$defs/citena.Citation"]]
        (is (= :schema/remote-ref
               (-> (schema/bundle-schema {"type" "object"
                                          "properties" {"c" {"$ref" bad-ref}}})
                   :errors first :code))
            (str "Expected :schema/remote-ref for $ref " bad-ref)))
      (doseq [bad-id ["https://example.org/consumer.schema.json"
                      "ftp://example.org/consumer.schema.json"
                      "file:///tmp/consumer.schema.json"
                      "./consumer.schema.json"
                      "../consumer.schema.json"
                      "consumer.schema.json"
                      "/nix/store/abc/consumer.schema.json"]]
        (is (= :schema/remote-id
               (-> (schema/bundle-schema {"$id" bad-id
                                          "type" "object"})
                   :errors first :code))
            (str "Expected :schema/remote-id for $id " bad-id)))
      (is (= :schema/def-collision
             (-> (schema/bundle-schema {"type" "object"
                                        "properties" {"c" {"$ref" "urn:citena:schema:defs#/$defs/citena.ReleaseRange"}}
                                        "$defs" {"citena.ReleaseRange" {"type" "string"}}})
                 :errors first :code)))
      (is (= :schema/legacy-definitions
             (-> (schema/bundle-schema {"type" "object"
                                        "definitions" {"Local" {"type" "string"}}})
                 :errors first :code))))))

(deftest css-selector-container-schema-validation-test
  (let [exported (schema/export-json-schemas)
        citations-schema (get exported "citations.schema.json")
        sources-schema (get exported "sources.schema.json")
        ir-schema (get exported "ir.schema.json")
        defs-schema (get exported "defs.schema.json")
        base-hashes {:file_sha256 sha-a
                     :container_exact_sha256 sha-b
                     :container_norm_sha256 sha-c
                     :quote_sha256 sha-d}]
    (testing "defs.schema.json exports citena.CssSelector, citena.TextQuoteSelector, citena.RangeSelector, and citena.EpistemicEdge"
      (let [parsed (json/parse-string defs-schema)
            defs (get parsed "$defs")]
        (doseq [d ["citena.CssSelector" "citena.TextQuoteSelector" "citena.RangeSelector"
                   "citena.EpistemicEdge" "citena.EdgeRelation" "citena.EdgeWarrant"]]
          (is (contains? defs d) d))
        (doseq [retired ["citena.HtmlElementContainer" "citena.ExactSpan"
                         "citena.BorderSpan" "citena.TraceEdge"]]
          (is (not (contains? defs retired)) retired))))

    (testing "validates css containers with and without type, exclude, occurrence, and refinedBy across citations, sources, and ir"
      (let [c-minimal {:kind :css :value "article#main"}
            c-full {:kind :css
                    :type "CssSelector"
                    :value "main > article.docs"
                    :exclude [".copy-button" "nav.toc" "time"]
                    :occurrence 2
                    :refinedBy {:type "TextQuoteSelector"
                                :exact "hello"
                                :match_mode :rendered_text}}]
        (is (result/ok? (schema/validate :citena/Container c-minimal)))
        (is (result/ok? (schema/validate :citena/Container c-full)))
        (is (empty? (validate-draft-2020-12
                     citations-schema
                     (json/generate-string
                      {:schema_version 1
                       :citations [{:source_id "src-html"
                                    :mode "cite"
                                    :container {:kind "css"
                                                :type "CssSelector"
                                                :value "article#main"
                                                :exclude [".copy-button"]
                                                :occurrence 1}
                                    :span {:type "TextQuoteSelector"
                                           :exact "hello"
                                           :match_mode "rendered_text"}
                                    :hashes base-hashes}]}))))
        (is (empty? (validate-draft-2020-12
                     sources-schema
                     (json/generate-string
                      {:schema_version 1
                       :sources {"src-html" {:witness {:witness_id "w-html"
                                                       :kind "web_doc"
                                                       :url "https://example.org/doc"}
                                             :path "snapshots/doc.html"
                                             :container {:kind "css"
                                                         :value "article#main"}
                                             :span {:exact "hello" :match_mode "rendered_text"}
                                             :hashes base-hashes}}}))))
        (is (empty? (validate-draft-2020-12
                     ir-schema
                     (json/generate-string
                      {:schema_version 1
                       :nodes [{:id "n1"
                                :kind "prose"
                                :body "Claim."
                                :citations [{:source_id "src-html"
                                             :mode "cite"
                                             :container {:kind "css"
                                                         :value "section#api"
                                                         :exclude ["nav.toc"]}
                                             :span {:exact "hello" :match_mode "rendered_text"}
                                             :hashes base-hashes}]}]}))))))

    (testing "rejects unknown keys, legacy html_element/selector, empty values, empty exclude vectors, and non-positive occurrences"
      (doseq [bad-container [{:kind :css :value ""}
                             {:kind :css :value "article" :exclude []}
                             {:kind :css :value "article" :exclude [""]}
                             {:kind :css :value "article" :occurrence 0}
                             {:kind :css :value "article" :occurrence -1}
                             {:kind :css :value "article" :extra "nope"}
                             {:kind :html_element :selector "article"}]]
        (is (result/err? (schema/validate :citena/Container bad-container))
            (str "Expected Malli rejection for " (pr-str bad-container)))
        (is (seq (validate-draft-2020-12
                  citations-schema
                  (json/generate-string
                   {:schema_version 1
                    :citations [{:source_id "src-html"
                                 :mode "cite"
                                 :container (update bad-container :kind name)
                                 :span {:exact "hello" :match_mode "rendered_text"}
                                 :hashes base-hashes}]})))
            (str "Expected JSON Schema rejection for " (pr-str bad-container)))))))

(deftest volatility-policy-and-drift-stats-schemas-test
  (let [exported (schema/export-json-schemas)
        sources-schema (get exported "sources.schema.json")
        citations-schema (get exported "citations.schema.json")
        ir-schema (get exported "ir.schema.json")
        drift-schema (get exported "drift-report.schema.json")
        defs-map (get (json/parse-string (get exported "defs.schema.json")) "$defs")
        valid-summary {:total 0 :fresh 0 :suppressed_outer_churn 0 :ambient_update 0 :context_drift 0
                       :quote_drift 0 :unanchored 0 :failed 0 :rejected_alerts 0 :watch_gaps 0}
        valid-stats {:sources_loaded 0 :files_parsed 0 :containers_evaluated 0
                     :short_circuited_file 0 :short_circuited_container 0
                     :full_span_evaluations 0}]
    (testing "defs.schema.json exports policy, ignore-span, drift-stats, and snapshot-check definitions"
      (doseq [d ["citena.OuterChurnPolicy" "citena.IgnoreSpan" "citena.CheckPolicy"
                 "citena.SourceProfile" "citena.EvaluatedTo" "citena.DriftStats"
                 "citena.SnapshotVerdict" "citena.SnapshotCheckReport"]]
        (is (contains? defs-map d) d)))

    (testing "accepts valid profiles, check_policy, inherit_exclude, and rejects unknown keys, invalid outer_churn, and invalid CSS selectors"
      (is (result/ok? (schema/validate :citena/CheckPolicy
                                       {:outer_churn :suppress
                                        :html_exclude []
                                        :html_exclude_extra [".badge"]})))
      (is (result/ok? (schema/validate :citena/SourceProfile
                                       {:extends "volatile-web"
                                        :html_exclude ["nav.toc" "time"]})))
      (is (result/err? (schema/validate :citena/CheckPolicy {:outer_churn :ignore})))
      (is (result/err? (schema/validate :citena/CheckPolicy {:unknown_key true})))
      (is (= :schema/invalid-css-selector
             (-> (schema/validate :citena/CheckPolicy {:html_exclude ["p:contains(bad)"]})
                 :errors first :code)))
      (is (= :schema/invalid-css-selector
             (-> (schema/validate :citena/SourceProfile {:html_exclude_extra ["[a~=re]"]})
                 :errors first :code)))
      (is (seq (validate-draft-2020-12
                sources-schema
                (json/generate-string
                 {:schema_version 1
                  :profiles {"p" {:outer_churn "bogus"}}
                  :sources {}}))))
      (is (seq (validate-draft-2020-12
                sources-schema
                (json/generate-string
                 {:schema_version 1
                  :profiles {"p" {:unknown_profile_key true}}
                  :sources {}}))))
      (is (seq (validate-draft-2020-12
                citations-schema
                (json/generate-string
                 {:schema_version 1
                  :citations [{:source_id "s"
                               :mode "cite"
                               :check_policy {:extra_field true}}]}))))
      (is (seq (validate-draft-2020-12
                citations-schema
                (json/generate-string
                 {:schema_version 1
                  :citations [{:source_id "s"
                               :mode "cite"
                               :container {:kind "css"
                                           :value "main"
                                           :inherit_exclude "no"}
                               :span {:exact "x" :match_mode "rendered_text"}
                               :hashes {:file_sha256 sha-a
                                        :container_exact_sha256 sha-b
                                        :container_norm_sha256 sha-c
                                        :quote_sha256 sha-d}}]}))))
      (is (seq (validate-draft-2020-12
                ir-schema
                (json/generate-string
                 {:schema_version 1
                  :nodes [{:id "n1"
                           :kind "prose"
                           :body "Claim."
                           :citations [{:source_id "s"
                                        :mode "cite"
                                        :check_policy {:outer_churn "invalid"}}]}]}))))
      (is (seq (validate-draft-2020-12
                ir-schema
                (json/generate-string
                 {:schema_version 1
                  :nodes [{:id "n1"
                           :kind "prose"
                           :body "Claim."
                           :citations [{:source_id "s"
                                        :mode "cite"
                                        :check_policy {:unknown_key 1}}]}]}))))
      (is (seq (validate-draft-2020-12
                drift-schema
                (json/generate-string
                 {:schema_version 1
                  :strict true
                  :summary valid-summary
                  :stats (assoc valid-stats :wall_clock_ms 12)
                  :results []
                  :watch_gaps []}))))
      (is (seq (validate-draft-2020-12
                drift-schema
                (json/generate-string
                 {:schema_version 1
                  :strict true
                  :summary valid-summary
                  :stats (assoc valid-stats :sources_loaded -1)
                  :results []
                  :watch_gaps []}))))
      (is (seq (validate-draft-2020-12
                drift-schema
                (json/generate-string
                 {:schema_version 1
                  :strict true
                  :summary (assoc valid-summary :total 1 :fresh 1)
                  :stats valid-stats
                  :results [{:source_id "s"
                             :status "fresh"
                             :reason "unchanged"
                             :evaluated_to "line"
                             :short_circuited false
                             :failed false}]
                  :watch_gaps []}))))

      (testing "ignore_spans, quiet suppression, and snapshot-check schemas enforce closed constraints"
        (let [snapshot-schema (get exported "snapshot-check.schema.json")]
          (is (result/ok? (schema/validate :citena/IgnoreSpan {:start "(a" :end ")" :max_chars 32})))
          (is (result/ok? (schema/validate :citena/IgnoreSpan {:start "(a" :end ")"})))
          (doseq [bad-span [{:start "" :end ")"}
                            {:start "(" :end ""}
                            {:start "(" :end ")" :max_chars 0}
                            {:start "(" :end ")" :max_chars -5}
                            {:start "(" :end ")" :regex ".*"}]]
            (is (result/err? (schema/validate :citena/IgnoreSpan bad-span))
                (str "Expected Malli rejection for " (pr-str bad-span)))
            (is (seq (validate-draft-2020-12
                      sources-schema
                      (json/generate-string
                       {:schema_version 1
                        :profiles {"p" {:ignore_spans [bad-span]}}
                        :sources {}})))
                (str "Expected JSON Schema rejection for " (pr-str bad-span))))
          (is (seq (validate-draft-2020-12
                    citations-schema
                    (json/generate-string
                     {:schema_version 1
                      :citations [{:source_id "s"
                                   :mode "cite"
                                   :check_policy {:ignore_spans []}}]}))))
          (is (empty? (validate-draft-2020-12
                       drift-schema
                       (json/generate-string
                        {:schema_version 1
                         :strict true
                         :summary (assoc valid-summary :total 1 :fresh 1 :suppressed_outer_churn 1)
                         :stats valid-stats
                         :results [{:source_id "s"
                                    :status "fresh"
                                    :reason "outer_churn_suppressed"
                                    :outer_churn_suppressed true
                                    :evaluated_to "container"
                                    :short_circuited true
                                    :failed false}]
                         :watch_gaps []}))))
          (is (seq (validate-draft-2020-12
                    drift-schema
                    (json/generate-string
                     {:schema_version 1
                      :strict true
                      :summary (dissoc valid-summary :suppressed_outer_churn)
                      :stats valid-stats
                      :results []
                      :watch_gaps []}))))
          (is (seq (validate-draft-2020-12
                    snapshot-schema
                    (json/generate-string
                     {:schema_version 1
                      :source_id "s"
                      :verdict "identical"
                      :raw_changed false
                      :kernel_changed false
                      :should_update false
                      :outer_churn "suppress"
                      :kernel_only false
                      :observed_file_sha256 sha-a
                      :citations_checked 0
                      :affected_citation_ids []
                      :stats valid-stats
                      :results []
                      :extra_field true})))))))))

(deftest build-ir-node-schemas-extension-helper-test
  (testing "downstream consumers can extend all 7 core Ir*Node schemas without copy-pasting"
    (let [custom-leaf [:map {:closed true}
                       [:kind [:= :custom_rule]]
                       [:id :citena/NonEmptyString]
                       [:rule_id :citena/NonEmptyString]]
          ext-defs (merge {:demo/CustomRuleNode custom-leaf}
                          (schema/build-ir-node-schemas
                           {:node-ref :demo/DemoNode
                            :extra-common-entries [[:tier {:optional true} [:enum :frontier :standard :compact]]]
                            :extra-branches [[:custom_rule [:ref :demo/CustomRuleNode]]]}))
          reg (schema/extend-registry ext-defs)
          valid-section {:kind :section
                         :id "sec-1"
                         :tier :frontier
                         :children [{:kind :prose
                                     :id "p-1"
                                     :tier :compact
                                     :body "Concise guidance."}
                                    {:kind :custom_rule
                                     :id "r-1"
                                     :rule_id "demo.rule"}]}
          bad-extra-key (assoc valid-section :unknown_field true)]
      (is (every? #(contains? ext-defs (keyword "demo" %))
                  (vals schema/ir-node-schema-names)))
      (is (result/ok? (schema/validate :demo/DemoNode valid-section {:registry reg})))
      (is (result/err? (schema/validate :demo/DemoNode bad-extra-key {:registry reg}))))))

(deftest track-ref-ancestry-and-bare-archive-store-schema-test
  (testing "VcsFileWitness accepts optional track_ref and rejects empty or ephemeral rewrite fields"
    (is (result/ok? (schema/validate :citena/VcsFileWitness
                                     {:kind :vcs_file
                                      :vcs "git"
                                      :rev "0123456789abcdef"
                                      :path "docs/guide.md"
                                      :track_ref "refs/heads/main"})))
    (is (result/ok? (schema/validate :citena/VcsFileWitness
                                     {:kind :vcs_file
                                      :vcs "jj"
                                      :rev "klyqmpuxvwz"
                                      :path "docs/notes.md"
                                      :track_ref "main"})))
    (is (result/err? (schema/validate :citena/VcsFileWitness
                                      {:kind :vcs_file
                                       :rev "0123456789abcdef"
                                       :path "docs/guide.md"
                                       :track_ref ""})))
    (is (result/err? (schema/validate :citena/VcsFileWitness
                                      {:kind :vcs_file
                                       :rev "0123456789abcdef"
                                       :path "docs/guide.md"
                                       :ancestry_status :non_fast_forward}))))

  (testing "AncestryStatus accepts only canonical VCS-neutral values"
    (doseq [st [:fast_forward :non_fast_forward :unrelated :unknown]]
      (is (result/ok? (schema/validate :citena/AncestryStatus st))))
    (is (result/err? (schema/validate :citena/AncestryStatus :rebased))))

  (testing "stores.<vcs> validates read-only bare_archive_dir roots and structured store entries"
    (let [raw-cfg {"stores" {"git" ["https://example.org/org/repo.git"
                                    {"kind" "bare_archive_dir"
                                     "path" "/srv/bare-archives"
                                     "read_only" true
                                     "layout" "host/owner/repo.git"}
                                    {"path" "/var/cache/mirrors/repo.git"
                                     "writable" true}
                                    {"kind" "swhid"
                                     "locator" "swh:1:dir:94a9ed024d3859793618152ea559a168bbcbb5e2"}]}}
          decoded (schema/decode :citena/Config raw-cfg)]
      (is (result/ok? (schema/validate :citena/Config decoded)) (pr-str decoded))
      (is (result/ok? (defaults/validate-override raw-cfg))))
    (doseq [bad-entry [{:kind :bare_archive_dir}
                       {:kind :bare_archive_dir :path "/srv/bare" :writable true}
                       {:kind :bare_archive_dir :path "/srv/bare" :read_only false}
                       {:kind :unknown_store :path "/srv/other"}
                       {}]]
      (let [cfg {:stores {"git" [bad-entry]}}]
        (is (result/err? (schema/validate :citena/Config cfg)) (pr-str bad-entry))
        (is (result/err? (defaults/validate-override cfg)) (pr-str bad-entry))))))

(deftest w3c-web-annotation-robust-links-and-epistemic-edges-schema-test
  (testing "Origin accepts cited/original/uncited and rejects legacy derived/untraced fail-closed"
    (doseq [origin [:cited :original :uncited]]
      (is (result/ok? (schema/validate :citena/Origin origin)) (pr-str origin)))
    (doseq [legacy [:derived :untraced]]
      (let [res (schema/validate :citena/Origin legacy)]
        (is (result/err? res) (pr-str legacy))
        (is (= :schema/invalid (-> res :errors first :code)) (pr-str legacy)))))

  (testing "Robust Links version_date works across all seven witness kinds and version_url works on web_doc and bibliographic while rejecting archive_url and accessed_at"
    (let [seven-witnesses [{:kind :vcs_file :rev "abc1234" :path "README.md" :version_date "2026-04-01"}
                           {:kind :discussion :repo "org/r" :number 1 :version_date "2026-04-01"}
                           {:kind :change_request :repo "org/r" :number 2 :version_date "2026-04-01"}
                           {:kind :ci_run :run_id 9 :version_date "2026-04-01"}
                           {:kind :web_doc :url "https://example.org" :version_url "https://archive.example.org/1" :version_date "2026-04-01"}
                           {:kind :bibliographic :title "Book" :version_url "https://archive.example.org/book" :version_date "2026-04-01"}
                           {:kind :external :provider "p" :id "1" :version_date "2026-04-01"}]]
      (doseq [w seven-witnesses]
        (is (result/ok? (schema/validate :citena/Witness w)) (pr-str w))
        (is (result/err? (schema/validate :citena/Witness (-> w (dissoc :version_date) (assoc :accessed_at "2026-04-01"))))
            (pr-str w)))))

  (testing "RangeSelector accepts W3C startSelector/endSelector bounds and rejects legacy BorderSpan start/end"
    (let [valid-range {:type "RangeSelector"
                       :startSelector {:type "TextQuoteSelector" :exact "Alpha" :prefix "Lead "}
                       :endSelector {:type "TextQuoteSelector" :exact "Omega" :suffix " tail"}
                       :match_mode :raw_markdown}
          concise-range {:startSelector {:exact "Alpha"}
                         :endSelector {:exact "Omega"}
                         :match_mode :raw_markdown}
          legacy-border {:start "Alpha" :end "Omega" :match_mode :raw_markdown}]
      (is (result/ok? (schema/validate :citena/SpanSelector valid-range)))
      (is (result/ok? (schema/validate :citena/SpanSelector concise-range)))
      (is (result/err? (schema/validate :citena/SpanSelector legacy-border)))))

  (testing "EpistemicEdge and TraceTarget support concise strings and typed relation/warrant edges"
    (let [raw-targets ["src-1"
                       {"to" "node-2"
                        "relation" "supports"
                        "warrant" {"kind" "empirical_benchmark"
                                   "summary" "Verified on corpus."
                                   "verifier" "citena-bench"
                                   "artifact_sha256" sha-a
                                   "details" {"runs" 3}}}]
          decoded (mapv #(schema/decode :citena/TraceTarget %) raw-targets)]
      (doseq [t decoded]
        (is (result/ok? (schema/validate :citena/TraceTarget t)) (pr-str t)))
      (is (= :supports (get-in decoded [1 :relation])))
      (is (= {:runs 3} (get-in decoded [1 :warrant :details])))
      (is (result/ok? (schema/validate :citena/EpistemicEdge
                                       (assoc (second decoded) :from "node-1"))))
      (is (result/err? (schema/validate :citena/TraceTarget
                                        {:to "node-2" :relation :unknown_rel})))
      (is (result/err? (schema/validate :citena/TraceTarget
                                        {:to "node-2" :warrant {:kind "k" :extra true}}))))))
