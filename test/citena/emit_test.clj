(ns citena.emit-test
  (:require
   [citena.compose :as compose]
   [citena.emit :as emit]
   [citena.emit.markdown :as emit-md]
   [citena.emit.provenance :as emit-prov]
   [citena.emit.rationale :as emit-rat]
   [citena.path :as path]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private sha-a
  (str "sha256:" (apply str (repeat 64 "a"))))

(def ^:private sha-b
  (str "sha256:" (apply str (repeat 64 "b"))))

(defn- build-sample-ctx
  []
  (let [sources {"src-priv" {:witness {:witness_id "w-priv"
                                       :kind :local_file
                                       :work_id "wk-1"
                                       :path "private/internal-handbook.md"}}
                 "src-pub" {:witness {:witness_id "w-pub"
                                      :kind :web_doc
                                      :work_id "wk-1"
                                      :url "https://example.org/spec"}}}
        works {"wk-1" {:work_id "wk-1"
                       :title "Example Spec"
                       :authors ["Example Author"]}}
        ir-doc {:schema_version 1
                :nodes [{:id "sec-core"
                         :kind :section
                         :title "Core Rules"
                         :children [{:id "r-keep"
                                     :kind :prose
                                     :origin :cited
                                     :body "Keep pure logic separate from I/O."
                                     :traces_to ["src-priv" "src-pub"]
                                     :citations [{:source_id "src-priv"
                                                  :mode :diverge
                                                  :path "private/internal-handbook.md"
                                                  :span {:exact "Secret verbatim passage."
                                                         :match_mode :raw_markdown}
                                                  :hashes {:file_sha256 sha-a
                                                           :quote_sha256 sha-b}
                                                  :notes "Adapted from private/internal-handbook.md."
                                                  :reasons [{:audience :maintainer
                                                             :text "Do not cite private/internal-handbook.md verbatim."}]}]
                                     :reasons [{:audience :maintainer
                                                :text "Core invariant for maintainability."}]
                                     :rejected_alternatives [{:option "Global mutable state"
                                                              :witness_ids ["w-priv"]
                                                              :reasons [{:audience :maintainer
                                                                         :text "Breaks replayability."}]}]}
                                    {:id "r-drop"
                                     :kind :prose
                                     :body "Dropped rule."
                                     :tags ["drop-me"]}]}]}
        classifier (fn [node _ctx]
                     (when (some #{"drop-me"} (:tags node))
                       {:disposition :omitted
                        :reason {:audience :maintainer
                                 :text "Pruned for compact target."}}))
        assembled (:value (compose/assemble ir-doc {:node-classifier classifier}))]
    (assoc assembled
           :works works
           :sources sources
           :ledgers [{:ledger_id "obs-1"
                      :as_of "2026-04-01"
                      :summary {:total 1
                                :confirmed 1
                                :changed 0
                                :inconclusive 0
                                :expired 0
                                :hash_drifted 0
                                :hash_missing 0
                                :release_triggered 0}}])))

(deftest deterministic-emission-and-privacy-redaction-test
  (let [ctx (build-sample-ctx)
        out-a (emit/emit ctx)
        out-b (emit/emit ctx)]
    (is (result/ok? out-a) (pr-str out-a))
    (is (= (:value out-a) (:value out-b)))
    (let [files (:value out-a)
          md (get files "output.md")
          rat (get files "rationale.md")
          prov-str (get files "provenance.yaml")
          prov-parsed (yaml/parse-string prov-str {:key-fn keyword})
          prov (:value prov-parsed)]
      (is (= ["output.md" "provenance.yaml" "rationale.md"] (vec (keys files))))
      (is (result/ok? prov-parsed) (pr-str prov-parsed))

      (testing "primary Markdown contains clean ATX headings and zero maintainer leakage"
        (is (string/includes? md "# Core Rules"))
        (is (string/includes? md "Keep pure logic separate from I/O."))
        (is (not (string/includes? md "Core invariant for maintainability.")))
        (is (not (string/includes? md "private/internal-handbook.md")))
        (is (not (string/includes? md "Dropped rule."))))

      (testing "rationale.md documents maintainer rationale, omissions, alternatives, and diverge notes redacted"
        (is (string/includes? rat "Core invariant for maintainability."))
        (is (string/includes? rat "Pruned for compact target."))
        (is (string/includes? rat "Global mutable state"))
        (is (string/includes? rat "Breaks replayability."))
        (is (string/includes? rat "Divergence notes"))
        (is (string/includes? rat "[redacted-local-file]"))
        (is (not (string/includes? rat "private/internal-handbook.md")))
        (is (not (string/includes? rat "Secret verbatim passage."))))

      (testing "provenance.yaml is deterministic key-sorted block-style YAML 1.2 and redacts private paths and excerpts"
        (is (= (:value (yaml/emit-string prov)) prov-str))
        (is (string/includes? prov-str "schema_version: 1\n"))
        (is (string/ends-with? prov-str "\n"))
        (is (result/ok? (emit-prov/validate-report (emit-prov/build-report ctx))))
        (is (not (string/includes? prov-str "private/internal-handbook.md")))
        (is (not (string/includes? prov-str "Secret verbatim passage.")))
        (is (string/includes? prov-str "[redacted-local-file]"))
        (is (string/includes? prov-str "[redacted-excerpt]"))
        (is (= 1 (count (:ledgers prov))))))))

(deftest primary-output-transform-and-multi-profile-projectors-test
  (let [ctx (build-sample-ctx)]
    (testing ":primary-output renames and wraps primary Markdown with frontmatter"
      (let [res (emit/emit ctx {:primary-output {:path "SKILL.md"
                                                 :transform (fn [md _ctx]
                                                              (str "---\nname: demo\n---\n\n" md))}})]
        (is (result/ok? res) (pr-str res))
        (let [files (:value res)]
          (is (= ["SKILL.md" "provenance.yaml" "rationale.md"] (vec (keys files))))
          (is (string/starts-with? (get files "SKILL.md") "---\nname: demo\n---\n\n# Core Rules")))))

    (testing ":emit-primary? false allows multi-profile projectors without path collisions"
      (let [projector (fn [rctx]
                        {"profiles/compact/SKILL.md" (emit-md/render rctx)
                         "profiles/full/SKILL.md" (emit-md/render rctx)})
            res (emit/emit ctx {:emit-primary? false
                                :projectors [projector]})]
        (is (result/ok? res) (pr-str res))
        (is (= ["profiles/compact/SKILL.md" "profiles/full/SKILL.md"
                "provenance.yaml" "rationale.md"]
               (vec (keys (:value res)))))))))

(deftest shared-path-and-utf8-helpers-test
  (testing "citena.path/normalize-relative-path respects :reject-directory-suffix? and :nul-code"
    (is (= "docs/a.md" (:value (path/normalize-relative-path "docs\\./a.md"))))
    (is (= "docs" (:value (path/normalize-relative-path "docs/" {:reject-directory-suffix? false}))))
    (is (= :emit/invalid-path
           (-> (path/normalize-relative-path "docs/" {:invalid-code :emit/invalid-path
                                                      :reject-directory-suffix? true})
               :errors first :code)))
    (is (= :sources/path-escape
           (-> (path/normalize-relative-path "a\u0000b" {:escape-code :sources/path-escape})
               :errors first :code)))
    (is (= :emit/invalid-path
           (-> (path/normalize-relative-path "a\u0000b" {:escape-code :emit/escaping-path
                                                         :nul-code :emit/invalid-path})
               :errors first :code))))

  (testing "citena.utf8/decode-strict decodes valid UTF-8 and rejects malformed sequences"
    (let [ok-res (utf8/decode-strict (.getBytes "hello — citena" "UTF-8"))
          bad-bytes (byte-array [(unchecked-byte 0xC3) (unchecked-byte 0x28)])
          bad-res (utf8/decode-strict bad-bytes {:error-code :custom/bad-utf8
                                                 :error-prefix "Bad UTF-8"})]
      (is (= {:ok true :value "hello — citena"} ok-res))
      (is (result/err? bad-res))
      (is (= :custom/bad-utf8 (-> bad-res :errors first :code))))))

(deftest duplicate-and-escaping-path-rejection-test
  (let [ctx (build-sample-ctx)]
    (testing "rejects duplicate output paths"
      (let [res (emit/emit ctx {:primary-output {:path "SKILL.md"}
                                :projectors [(fn [_] {"SKILL.md" "collide"})]})]
        (is (result/err? res))
        (is (= :emit/duplicate-path (-> res :errors first :code)))))

    (testing "rejects escaping relative paths and leading slashes"
      (doseq [bad-path ["../escape.md" "profiles/../../escape.md" "/etc/passwd" "C:/temp/a.md"]]
        (let [res (emit/emit ctx {:projectors [(fn [_] {bad-path "bad"})]})]
          (is (result/err? res) bad-path)
          (is (= :emit/escaping-path (-> res :errors first :code)) bad-path))))

    (testing "normalizes clean relative paths"
      (is (= {:ok true :value "profiles/a/SKILL.md"}
             (emit/normalize-relative-path "./profiles/a//SKILL.md"))))

    (testing "direct rationale render helper supports show-private interactively"
      (let [shown (emit-rat/render ctx {:show-private true})]
        (is (string/includes? shown "private/internal-handbook.md"))))

    (testing "rejects trailing /. and control characters in emitted paths"
      (doseq [bad-path ["profiles/a/." "." "profiles/a/" "a\nb.md" "a\rb.md" "a\u0000b.md"]]
        (let [res (emit/normalize-relative-path bad-path)]
          (is (result/err? res) (pr-str bad-path))
          (is (= :emit/invalid-path (-> res :errors first :code)) (pr-str bad-path)))))))

(deftest private-path-scrubbing-overridden-witness-and-short-path-test
  (let [sources {"src-override" {:path "override/alias-path.md"
                                 :witness {:witness_id "w-nested"
                                           :kind :local_file
                                           :path "secret/nested-witness.md"}}
                 "src-short" {:witness {:witness_id "w-short"
                                        :kind :local_file
                                        :path "prose"}}}
        ir-doc {:schema_version 1
                :nodes [{:id "r-1"
                         :kind :prose
                         :body "Clean prose output."
                         :citations [{:source_id "src-override"
                                      :mode :diverge
                                      :path "override/cit-path.md"
                                      :notes "Compare override/cit-path.md and secret/nested-witness.md."}
                                     {:source_id "src-short"
                                      :mode :cite
                                      :notes "Mentioned prose in notes."}]}]}
        assembled (:value (compose/assemble ir-doc))
        ctx (assoc assembled :sources sources)
        rat (emit-rat/render ctx)
        prov-report (emit-prov/build-report ctx)
        prov-str (emit-prov/render ctx)]
    (testing "scrubs overridden citation, source, and nested witness paths alike"
      (is (string/includes? rat "Compare [redacted-local-file] and [redacted-local-file]."))
      (is (not (string/includes? rat "secret/nested-witness.md")))
      (is (not (string/includes? rat "override/cit-path.md")))
      (is (not (string/includes? prov-str "secret/nested-witness.md")))
      (is (not (string/includes? prov-str "override/cit-path.md"))))

    (testing "short private path does not corrupt structural :kind or break schema validation"
      (is (= "prose" (get-in prov-report [:nodes 0 :kind])))
      (is (= "[redacted-local-file]"
             (get-in prov-report [:nodes 0 :citations 1 :witness :path])))
      (is (= "Mentioned [redacted-local-file] in notes."
             (get-in prov-report [:nodes 0 :citations 1 :notes])))
      (is (result/ok? (emit-prov/validate-report prov-report)))
      (is (sorted? (:works prov-report)))
      (is (sorted? (:witnesses prov-report))))))

(deftest provenance-report-emits-typed-epistemic-edges-test
  (let [sources {"src-base" {:witness {:witness_id "w-base"
                                       :kind :web_doc
                                       :url "https://example.org/base"}}}
        ir-doc {:schema_version 1
                :nodes [{:id "n-base"
                         :kind :prose
                         :origin :cited
                         :citations [{:source_id "src-base" :mode :cite}]
                         :body "Base principle."}
                        {:id "n-orig"
                         :kind :prose
                         :origin :original
                         :body "Original preference."}
                        {:id "n-child"
                         :kind :prose
                         :origin :cited
                         :body "Derived rule."
                         :traces_to ["n-base"
                                     {:to "n-base"
                                      :relation :derives_from
                                      :warrant {:kind "editorial"
                                                :summary "Direct derivation."}}]}]}
        assembled (:value (compose/assemble ir-doc))
        report (emit-prov/build-report (assoc assembled :sources sources))]
    (is (result/ok? (emit-prov/validate-report report)) (pr-str (emit-prov/validate-report report)))
    (is (= [{:from "n-child" :to "n-base"}
            {:from "n-child"
             :to "n-base"
             :relation :derives_from
             :warrant {:kind "editorial" :summary "Direct derivation."}}]
           (:traces_to report)))
    (is (= {:cited 2 :original 1 :uncited 0}
           (get-in report [:first_party_frontier :counts])))))