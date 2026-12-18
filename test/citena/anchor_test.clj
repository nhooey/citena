(ns citena.anchor-test
  (:require
   [citena.anchor :as anchor]
   [citena.hash :as hash]
   [citena.markdown :as markdown]
   [citena.markdown.commonmark :as commonmark]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sample-doc
  (str "# Guide\n\n"
       "Use **strict** checks for every *quote* and repeat target twice: target and target.\n\n"
       "```clojure\n"
       "(defn greet [] \"hi\")\n"
       "```\n"))

(deftest three-level-structural-anchor-test
  (let [res (anchor/resolve-anchor
             sample-doc
             {:container {:kind :heading_section
                          :heading_path ["Guide"]}
              :span {:exact "Use **strict** checks"
                     :match_mode :raw_markdown}})]
    (is (result/ok? res))
    (let [{:keys [quote hashes]} (:value res)]
      (is (= "Use **strict** checks" quote))
      (is (= (hash/sha256-string sample-doc) (:file_sha256 hashes)))
      (is (= (hash/sha256-string quote) (:quote_sha256 hashes)))
      (is (contains? hashes :container_exact_sha256))
      (is (contains? hashes :container_norm_sha256))
      (is (result/ok? (schema/validate :citena/AnchorHashes hashes))))))

(deftest whole-file-anchor-omits-container-hashes-test
  (let [toml "[section]\nkey = \"value\"\nflag = true\n"
        res (anchor/resolve-anchor
             toml
             {:span {:start "[section]"
                     :end "flag = true"
                     :match_mode :raw_markdown}})]
    (is (result/ok? res))
    (let [{:keys [quote hashes container]} (:value res)]
      (is (nil? container))
      (is (= "[section]\nkey = \"value\"\nflag = true" quote))
      (is (not (contains? hashes :container_exact_sha256)))
      (is (not (contains? hashes :container_norm_sha256)))
      (is (= (hash/sha256-string toml) (:file_sha256 hashes)))
      (is (result/ok? (schema/validate :citena/Anchor
                                       {:source_id "src-toml"
                                        :span {:start "[section]"
                                               :end "flag = true"
                                               :match_mode :raw_markdown}
                                        :hashes hashes}))))))

(deftest raw-markdown-vs-rendered-text-match-mode-test
  (let [raw-res (anchor/resolve-anchor
                 sample-doc
                 {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                  :span {:exact "**strict** checks for every *quote*"
                         :match_mode :raw_markdown}})
        rendered-res (anchor/resolve-anchor
                      sample-doc
                      {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                       :span {:exact "strict checks for every quote"
                              :match_mode :rendered_text}})
        wrong-mode (anchor/resolve-anchor
                    sample-doc
                    {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                     :span {:exact "strict checks for every quote"
                            :match_mode :raw_markdown}})]
    (is (result/ok? raw-res))
    (is (result/ok? rendered-res))
    (is (= "strict checks for every quote" (:quote (:value rendered-res))))
    (is (result/err? wrong-mode))
    (is (= :anchor/missing-span (-> wrong-mode :errors first :code)))))

(deftest ambiguous-border-and-occurrence-disambiguation-test
  (testing "rejects unindexed duplicate span without tighter borders"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :match_mode :raw_markdown}})]
      (is (result/err? res))
      (is (= :anchor/ambiguous-span (-> res :errors first :code)))))

  (testing "disambiguates with 1-based occurrence"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :occurrence 2
                       :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (is (= 2 (:occurrence (:value res))))))

  (testing "disambiguates with prefix/suffix borders"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :prefix "and "
                       :suffix "."
                       :match_mode :raw_markdown}})]
      (is (result/ok? res))
      (is (= "target" (:quote (:value res))))))

  (testing "reports border-mismatch when exact exists without matching borders"
    (let [res (anchor/resolve-anchor
               sample-doc
               {:container {:kind :paragraph :heading_path ["guide"] :index 0}
                :span {:exact "target"
                       :prefix "nope "
                       :match_mode :raw_markdown}})]
      (is (result/err? res))
      (is (= :anchor/border-mismatch (-> res :errors first :code))))))

(deftest rejects-line-range-and-unsupported-containers-test
  (let [line-range-res (anchor/resolve-anchor
                        sample-doc
                        {:container {:kind :line_range :start 1 :end 2}
                         :span {:exact "Guide" :match_mode :raw_markdown}})
        code-form-res (anchor/resolve-anchor
                       sample-doc
                       {:container {:kind :code_form
                                    :language "clojure"
                                    :node_type "list_lit"
                                    :symbol_path ["greet"]}
                        :span {:exact "greet" :match_mode :raw_markdown}})]
    (is (= :anchor/unsupported-container (-> line-range-res :errors first :code)))
    (is (= :anchor/unsupported-container (-> code-form-res :errors first :code)))))

(deftest duplicate-heading-and-fenced-code-lang-selection-test
  (let [doc "# Sec\n\nOne.\n\n# Sec\n\nTwo.\n\n```python\nprint(1)\n```\n\n```clojure\n(+ 1 2)\n```\n"
        by-slug (anchor/resolve-anchor doc {:container {:kind :heading_section :heading_path ["sec-1"]}
                                            :span {:exact "Two." :match_mode :raw_markdown}})
        by-occ (anchor/resolve-anchor doc {:container {:kind :heading_section :heading_path ["Sec"] :occurrence 2}
                                           :span {:exact "Two." :match_mode :raw_markdown}})
        by-lang (anchor/resolve-anchor doc {:container {:kind :fenced_code :heading_path ["sec-1"] :lang "clojure" :index 1}
                                            :span {:exact "(+ 1 2)" :match_mode :raw_markdown}})
        doc-wide-by-lang (anchor/resolve-anchor doc {:container {:kind :fenced_code :lang "clojure" :index 0}
                                                     :span {:exact "(+ 1 2)" :match_mode :raw_markdown}})]
    (is (result/ok? by-slug))
    (is (result/ok? by-occ))
    (is (= (:hashes (:value by-slug)) (:hashes (:value by-occ))))
    (is (result/ok? by-lang))
    (is (= "(+ 1 2)" (:quote (:value by-lang))))
    (is (result/ok? doc-wide-by-lang))
    (is (= "(+ 1 2)" (:quote (:value doc-wide-by-lang))))))

(deftest emitted-container-addresses-round-trip-test
  (let [doc (str "Preamble paragraph.\n\n"
                 "```py\nprint(1)\n```\n\n"
                 "```clj\n(+ 1 2)\n```\n\n"
                 "# Sec\n\n"
                 "> Quoted line.\n\n"
                 "- Item one\n\n"
                 "```python\nprint(2)\n```\n\n"
                 "```clojure\n(* 2 3)\n```\n\n"
                 "| a | b |\n| - | - |\n| 1 | 2 |\n")
        containers (:value (markdown/parse-containers (commonmark/parser) doc))]
    (is (seq containers))
    (doseq [c containers]
      (let [res (anchor/resolve-anchor doc {:container (:address c)
                                            :span {:exact (:text c)
                                                   :match_mode :raw_markdown}})]
        (is (result/ok? res) (pr-str (:address c)))
        (is (= (:address c) (get-in (:value res) [:container :address])))
        (is (= (:text c) (:quote (:value res))))))))

(defspec repeated-token-requires-occurrence-and-resolves-every-index 30
  (prop/for-all [n (gen/choose 2 6)]
                (let [body (apply str (interpose " " (repeat n "tok")))
                      doc (str "# H\n\n" body "\n")
                      amb (anchor/resolve-anchor doc {:container {:kind :paragraph :heading_path ["h"] :index 0}
                                                      :span {:exact "tok" :match_mode :raw_markdown}})
                      all-ok? (every? (fn [k]
                                        (result/ok?
                                         (anchor/resolve-anchor
                                          doc
                                          {:container {:kind :paragraph :heading_path ["h"] :index 0}
                                           :span {:exact "tok" :occurrence k :match_mode :raw_markdown}})))
                                      (range 1 (inc n)))]
                  (and (= :anchor/ambiguous-span (-> amb :errors first :code))
                       all-ok?))))
