(ns citena.privacy-test
  (:require
   [citena.defaults :as defaults]
   [citena.privacy :as privacy]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private path-placeholder
  (:redacted_path_placeholder (defaults/section :privacy)))

(def ^:private excerpt-placeholder
  (:redacted_excerpt_placeholder (defaults/section :privacy)))

(deftest redact-witness-test
  (let [local-w {:witness_id "w-local"
                 :kind :local_file
                 :path "/private/notes/secret.md"
                 :span {:exact "confidential verbatim quote"
                        :prefix "before "
                        :suffix " after"
                        :match_mode :raw_markdown}}
        public-w {:witness_id "w-git"
                  :kind :vcs_file
                  :repo "https://example.org/org/repo.git"
                  :rev "0123456789abcdef"
                  :path "docs/guide.md"
                  :span {:exact "public quote"
                         :match_mode :raw_markdown}}
        copyrighted-w {:witness_id "w-book"
                       :kind :bibliographic
                       :title "Reference Book"
                       :copyrighted true
                       :excerpt "protected passage"}]
    (testing "redacts local_file paths and excerpts by default"
      (let [r (privacy/redact-witness local-w)]
        (is (= path-placeholder (:path r)))
        (is (= excerpt-placeholder (get-in r [:span :exact])))
        (is (= excerpt-placeholder (get-in r [:span :prefix])))
        (is (= excerpt-placeholder (get-in r [:span :suffix])))
        (is (true? (:redacted r)))))

    (testing "leaves public non-copyrighted witnesses intact"
      (is (= public-w (privacy/redact-witness public-w))))

    (testing "redacts copyrighted excerpts while preserving bibliographic metadata"
      (let [r (privacy/redact-witness copyrighted-w)]
        (is (= "Reference Book" (:title r)))
        (is (= excerpt-placeholder (:excerpt r)))
        (is (true? (:redacted r)))))

    (testing "preserves private fields only when :show-private is explicitly boolean true"
      (is (= local-w (privacy/redact-witness local-w {:show-private true})))
      (doseq [bad-flag ["false" 1 :yes]]
        (let [r (privacy/redact-witness local-w {:show-private bad-flag})]
          (is (= path-placeholder (:path r)) (pr-str bad-flag))
          (is (= excerpt-placeholder (get-in r [:span :exact])) (pr-str bad-flag)))))

    (testing "redacts wrapper source/citation maps carrying a nested private :witness"
      (let [wrapper {:witness {:witness_id "w-local"
                               :kind :local_file
                               :path "/private/a.md"}
                     :path "/private/a.md"
                     :span {:exact "secret"}}
            r (privacy/redact-witness wrapper)]
        (is (= path-placeholder (get-in r [:witness :path])))
        (is (= path-placeholder (:path r)))
        (is (= excerpt-placeholder (get-in r [:span :exact])))
        (is (true? (:redacted r)))))))

(deftest redact-diff-test
  (let [diff-entry {:witness {:witness_id "w-local"
                              :kind :local_file
                              :path "/private/notes/secret.md"}
                    :expected "secret expected text"
                    :actual "secret actual text"
                    :diff "-secret expected\n+secret actual"
                    :lines ["-secret expected" "+secret actual"]
                    :hashes {:file_sha256 "sha256:0000000000000000000000000000000000000000000000000000000000000000"}}]
    (testing "redacts diff text and nested local_file witness while preserving hashes"
      (let [r (privacy/redact-diff diff-entry)]
        (is (= path-placeholder (get-in r [:witness :path])))
        (is (= excerpt-placeholder (:expected r)))
        (is (= excerpt-placeholder (:actual r)))
        (is (= excerpt-placeholder (:diff r)))
        (is (= [excerpt-placeholder] (:lines r)))
        (is (= (:hashes diff-entry) (:hashes r)))
        (is (true? (:redacted r)))))

    (testing "preserves diff when :show-private true"
      (is (= diff-entry (privacy/redact-diff diff-entry {:show-private true}))))

    (testing "recurses into structured nested :diff maps instead of collapsing them to strings"
      (let [nested-diff {:witness {:witness_id "w-local"
                                   :kind :local_file
                                   :path "/private/notes/secret.md"}
                         :diff {:expected "old secret"
                                :actual "new secret"
                                :diff "-old\n+new"
                                :lines ["-old" "+new"]}}
            r (privacy/redact-diff nested-diff)]
        (is (map? (:diff r)))
        (is (= excerpt-placeholder (get-in r [:diff :expected])))
        (is (= excerpt-placeholder (get-in r [:diff :actual])))
        (is (= excerpt-placeholder (get-in r [:diff :diff])))
        (is (= [excerpt-placeholder] (get-in r [:diff :lines])))
        (is (true? (get-in r [:diff :redacted])))))

    (testing "fails closed for map-valued path/excerpt fields and :diff maps with unknown keys"
      (let [dirty {:witness {:witness_id "w-local"
                             :kind :local_file
                             :path "/secret/a.md"}
                   :diff {:other "SECRET_DIFF_VALUE"
                          :expected "old"}
                   :excerpt {:text "SECRET_EXCERPT_VALUE"}
                   :path {:raw "/secret/nested.md"}}
            r (privacy/redact-diff dirty)]
        (is (= excerpt-placeholder (:diff r)))
        (is (= excerpt-placeholder (:excerpt r)))
        (is (= path-placeholder (:path r)))
        (is (not (string/includes? (pr-str r) "SECRET_DIFF_VALUE")))
        (is (not (string/includes? (pr-str r) "SECRET_EXCERPT_VALUE")))
        (is (not (string/includes? (pr-str r) "/secret/nested.md")))))

    (testing "handles keyword-keyed and string-keyed sorted-maps without throwing ClassCastException"
      (let [sm-kw (sorted-map :witness (sorted-map :witness_id "w-local"
                                                   :kind :local_file
                                                   :path "/secret/sorted.md")
                              :excerpt "sorted secret")
            sm-str (sorted-map "witness" (sorted-map "witness_id" "w-local"
                                                     "kind" "local_file"
                                                     "path" "/secret/sorted-str.md")
                               "excerpt" "sorted str secret")
            r-kw (privacy/redact-provenance sm-kw)
            r-str (privacy/redact-provenance sm-str)]
        (is (= path-placeholder (get-in r-kw [:witness :path])))
        (is (= excerpt-placeholder (:excerpt r-kw)))
        (is (= path-placeholder (get-in r-str ["witness" "path"])))
        (is (= excerpt-placeholder (get r-str "excerpt")))))))

(deftest redact-provenance-test
  (let [prov {:works {"wk-1" {:work_id "wk-1" :title "Public Spec"}}
              :witnesses [{"witness_id" "w-local"
                           "kind" "local_file"
                           "path" "/private/file.txt"
                           "quote" "private quote"}
                          {:witness_id "w-public"
                           :kind :web_doc
                           :url "https://example.org/spec"
                           :exact "public snippet"}]
              :diffs [{:witness {:witness_id "w-local" :kind :local_file :path "/private/file.txt"}
                       :expected "old secret"
                       :actual "new secret"}]
              :entries [{:witness {:witness_id "w-copy"
                                   :kind :bibliographic
                                   :copyrighted true}
                         :path "catalog/entry.md"
                         :span {:exact "verbatim protected text"}}]}]
    (testing "recursively redacts keyword-keyed and string-keyed private data"
      (let [r (privacy/redact-provenance prov)
            [local-w public-w] (:witnesses r)
            [diff-r] (:diffs r)
            [entry-r] (:entries r)]
        (is (= path-placeholder (get local-w "path")))
        (is (= excerpt-placeholder (get local-w "quote")))
        (is (= "public snippet" (:exact public-w)))
        (is (= path-placeholder (get-in diff-r [:witness :path])))
        (is (= excerpt-placeholder (:expected diff-r)))
        (is (= excerpt-placeholder (get-in entry-r [:span :exact])))))

    (testing "is idempotent"
      (let [once (privacy/redact-provenance prov)
            twice (privacy/redact-provenance once)]
        (is (= once twice))))

    (testing "bypasses redaction only when :show-private is explicitly boolean true"
      (is (= prov (privacy/redact-provenance prov {:show-private true})))
      (let [r (privacy/redact-provenance prov {:show-private "false"})]
        (is (= path-placeholder (get (first (:witnesses r)) "path")))))

    (testing "propagates private and local context into deeply nested descendant maps"
      (let [nested {:witness {:witness_id "w-local"
                              :kind :local_file
                              :path "/private/a.md"}
                    :recovery {:candidates [{:exact "secret candidate"
                                             :path "/private/a.md"}]}
                    :changes [{:expected "old secret" :actual "new secret"}]
                    :details {:excerpt "nested secret"}}
            r (privacy/redact-provenance nested)]
        (is (= excerpt-placeholder (get-in r [:recovery :candidates 0 :exact])))
        (is (= path-placeholder (get-in r [:recovery :candidates 0 :path])))
        (is (= excerpt-placeholder (get-in r [:changes 0 :expected])))
        (is (= excerpt-placeholder (get-in r [:changes 0 :actual])))
        (is (= excerpt-placeholder (get-in r [:details :excerpt])))))))

(deftest redact-private-web-and-cli-snapshot-paths-test
  (let [priv-web {:witness {:witness_id "w-web"
                            :kind :web_doc
                            :url "https://internal.example/spec"
                            :private true}
                  :path "snapshots/internal-spec.md"
                  :span {:exact "internal rule"}}
        priv-cli {:witness {:witness_id "w-cli"
                            :kind :local_cli
                            :command ["internal-tool" "dump"]
                            :visibility :private}
                  :path "snapshots/internal-cli.txt"
                  :span {:exact "secret flag"}}
        pub-web {:witness {:witness_id "w-web-pub"
                           :kind :web_doc
                           :url "https://example.org/spec"
                           :visibility :public}
                 :path "snapshots/public-spec.md"
                 :span {:exact "public rule"}}
        cpy-book {:witness {:witness_id "w-book"
                            :kind :bibliographic
                            :title "Reference Book"
                            :copyrighted true}
                  :path "refs/book.md"
                  :span {:exact "protected passage"}}]
    (testing "redacts :path and excerpts on private web_doc and local_cli snapshot entries"
      (let [rw (privacy/redact-witness priv-web)
            rc (privacy/redact-witness priv-cli)]
        (is (= path-placeholder (:path rw)))
        (is (= excerpt-placeholder (get-in rw [:span :exact])))
        (is (true? (:redacted rw)))
        (is (= path-placeholder (:path rc)))
        (is (= excerpt-placeholder (get-in rc [:span :exact])))
        (is (true? (:redacted rc)))))

    (testing "preserves paths on public web_doc snapshots and copyrighted bibliographic entries"
      (let [rp (privacy/redact-witness pub-web)
            rb (privacy/redact-witness cpy-book)]
        (is (= "snapshots/public-spec.md" (:path rp)))
        (is (= "public rule" (get-in rp [:span :exact])))
        (is (= "refs/book.md" (:path rb)))
        (is (= excerpt-placeholder (get-in rb [:span :exact]))))))

  (testing "redacts Robust Links version_url on private witnesses while preserving it on public witnesses"
    (let [priv-web {:witness {:witness_id "w-priv-web"
                              :kind :web_doc
                              :url "https://internal.example/spec"
                              :version_url "https://archive.internal.example/20260401/spec"
                              :version_date "2026-04-01"
                              :private true}}
          pub-web {:witness {:witness_id "w-pub-web"
                             :kind :web_doc
                             :url "https://example.org/spec"
                             :version_url "https://archive.example.org/20260401/spec"
                             :version_date "2026-04-01"
                             :visibility :public}}
          redacted-priv (privacy/redact-witness priv-web)
          shown-priv (privacy/redact-witness priv-web {:show-private true})
          redacted-pub (privacy/redact-witness pub-web)]
      (is (= path-placeholder (get-in redacted-priv [:witness :url])))
      (is (= path-placeholder (get-in redacted-priv [:witness :version_url])))
      (is (= "2026-04-01" (get-in redacted-priv [:witness :version_date])))
      (is (= "https://archive.internal.example/20260401/spec"
             (get-in shown-priv [:witness :version_url])))
      (is (= "https://archive.example.org/20260401/spec"
             (get-in redacted-pub [:witness :version_url]))))))
