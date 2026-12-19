(ns citena.schema-test
  (:require
   [cheshire.core :as json]
   [citena.result :as result]
   [citena.schema :as schema]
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

(deftest witness-variants-and-closed-maps-test
  (let [variants [{:witness_id "w-git"
                   :kind :git_span
                   :work_id "wk-1"
                   :repo "https://example.org/org/repo.git"
                   :rev "0123456789abcdef"
                   :path "README.md"}
                  {:witness_id "w-web"
                   :kind :web_doc
                   :url "https://example.org/doc"
                   :retrieved_at "2026-04-01"}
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
                   :isbn "978-0-00-000000-0"}]]
    (testing "accepts all six witness variants"
      (doseq [w variants]
        (is (result/ok? (schema/validate :citena/Witness w))
            (pr-str w))))

    (testing "rejects unknown keys and unknown witness kinds"
      (is (result/err? (schema/validate :citena/Witness
                                        (assoc (first variants) :extra true))))
      (is (result/err? (schema/validate :citena/Witness
                                        {:witness_id "w-bad" :kind :unknown}))))))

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
                           :span {:start "[section]"
                                  :end "flag = true"
                                  :match_mode :raw_markdown}
                           :hashes {:file_sha256 sha-a
                                    :quote_sha256 sha-d}}
        code-form-container {:kind :code_form
                             :language "clojure"
                             :node_type "list_lit"
                             :symbol_path ["citena.schema" "validate"]}]
    (testing "accepts structural, code_form, and whole-file anchors"
      (is (result/ok? (schema/validate :citena/Anchor structural-anchor)))
      (is (result/ok? (schema/validate :citena/Anchor whole-file-anchor)))
      (is (result/ok? (schema/validate :citena/Container code-form-container))))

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

(deftest exported-json-schemas-parity-and-draft-2020-12-test
  (let [exported (schema/export-json-schemas)]
    (testing "exports canonical schema names with Draft 2020-12 and zero remote $id"
      (is (= ["citations.schema.json" "drift-report.schema.json" "ir.schema.json"
              "ledger.schema.json" "provenance.schema.json" "sources.schema.json"
              "synth-lock.schema.json"]
             (vec (keys exported))))
      (doseq [[filename content] exported]
        (let [parsed (json/parse-string content)]
          (is (string/ends-with? content "\n") filename)
          (is (= "https://json-schema.org/draft/2020-12/schema"
                 (get parsed "$schema"))
              filename)
          (is (not (contains? parsed "definitions")) filename)
          (is (nil? (re-find #"\"\$id\"\s*:\s*\"https?://" content)) filename))))

    (testing "matches checked-in schemas/ byte-for-byte"
      (doseq [[filename content] exported]
        (let [checked-in (io/file "schemas" filename)]
          (is (.exists checked-in) (str "Missing checked-in schema: " filename))
          (is (= (slurp checked-in) content) (str "Snapshot mismatch: " filename)))))

    (testing "validates standalone valid and invalid fixtures via Draft 2020-12 validator"
      (doseq [base ["citations" "drift-report" "ir" "ledger" "provenance" "sources" "synth-lock"]]
        (let [schema-str (get exported (str base ".schema.json"))
              valid-str (slurp (io/file "test/fixtures/schemas" (str base ".valid.json")))
              invalid-str (slurp (io/file "test/fixtures/schemas" (str base ".invalid.json")))]
          (is (empty? (validate-draft-2020-12 schema-str valid-str))
              (str base ".valid.json should pass"))
          (is (seq (validate-draft-2020-12 schema-str invalid-str))
              (str base ".invalid.json should fail")))))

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

(defspec sha256-pattern-accepts-64-lowercase-hex 50
  (prop/for-all [chars (gen/vector (gen/elements (seq "0123456789abcdef")) 64)]
                (result/ok? (schema/validate :citena/Sha256 (str "sha256:" (apply str chars))))))

(defspec verification-statuses-are-closed 20
  (prop/for-all [status (gen/elements [:verified :partial :unverified :unsupported])]
                (result/ok? (schema/validate :citena/VerificationStatus status))))
