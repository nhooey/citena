(ns citena.recovery-test
  (:require
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.recovery :as recovery]
   [citena.result :as result]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]))

(def ^:private drifted-doc
  (str "# Intro\n\n"
       "Background paragraph with unrelated words.\n\n"
       "# Moved\n\n"
       "Prefix context before always validate anchor borders carefully and then suffix.\n"))

(deftest bitap-candidate-ranking-and-hashes-test
  (let [res (recovery/propose-candidates
             drifted-doc
             {:path "docs/guide.md"
              :container {:kind :paragraph :heading_path ["old"] :index 0}
              :span {:exact "always validate anchor border carefully"
                     :match_mode :raw_markdown}})]
    (is (result/ok? res))
    (let [{:keys [mutated candidates]} (:value res)
          top (first candidates)]
      (is (false? mutated))
      (is (seq candidates))
      (testing "ranks tightest paragraph container ahead of enclosing heading_section"
        (is (= :paragraph (get-in top [:container :kind])))
        (is (= ["moved"] (get-in top [:container :heading_path]))))
      (testing "proposes updated border selectors, hashes, and unified diff"
        (is (> (:score top) 0.9))
        (is (= "always validate anchor borders carefully" (get-in top [:span :exact])))
        (is (= :raw_markdown (get-in top [:span :match_mode])))
        (is (= (hash/sha256-string drifted-doc) (get-in top [:hashes :file_sha256])))
        (is (= (hash/sha256-string (get-in top [:span :exact]))
               (get-in top [:hashes :quote_sha256])))
        (is (contains? (:hashes top) :container_exact_sha256))
        (is (contains? (:hashes top) :container_norm_sha256))
        (is (string/includes? (get-in top [:diff :diff]) "--- pinned/docs/guide.md"))))))

(deftest whole-file-recovery-and-long-pattern-test
  (let [long-quote "This is a fairly long quoted sentence exceeding thirty-two Bitap bits cleanly."
        doc (str "Header\n" (string/replace long-quote "cleanly" "safely") "\nFooter\n")
        res (recovery/propose-candidates
             doc
             {:path "notes.txt"
              :span {:exact long-quote
                     :match_mode :raw_markdown}})]
    (is (result/ok? res))
    (let [top (first (:candidates (:value res)))]
      (is (some? top))
      (is (not (contains? (:hashes top) :container_exact_sha256)))
      (is (> (:score top) 0.85)))))

(deftest recovery-redacts-private-witness-by-default-test
  (let [path-placeholder (:redacted_path_placeholder (defaults/section :privacy))
        excerpt-placeholder (:redacted_excerpt_placeholder (defaults/section :privacy))
        anchor-spec {:path "/private/journal.md"
                     :witness {:witness_id "w-local"
                               :kind :local_file
                               :path "/private/journal.md"}
                     :container {:kind :paragraph :heading_path ["moved"] :index 0}
                     :span {:exact "always validate anchor border carefully"
                            :match_mode :raw_markdown}}
        redacted-res (recovery/propose-candidates drifted-doc anchor-spec)
        visible-res (recovery/propose-candidates drifted-doc anchor-spec {:show-private true})
        redacted-top (first (:candidates (:value redacted-res)))
        visible-top (first (:candidates (:value visible-res)))]
    (is (= path-placeholder (get-in redacted-top [:witness :path])))
    (is (= excerpt-placeholder (get-in redacted-top [:span :exact])))
    (is (= excerpt-placeholder (get-in redacted-top [:diff :diff])))
    (is (true? (:redacted redacted-top)))
    (is (= "/private/journal.md" (get-in visible-top [:witness :path])))
    (is (not (:redacted visible-top)))))

(deftest recovery-missing-pattern-returns-error-test
  (let [res (recovery/propose-candidates drifted-doc {:container {:kind :paragraph :index 0}})]
    (is (result/err? res))
    (is (= :recovery/missing-pattern (-> res :errors first :code)))))

(deftest recovery-surrogate-safe-and-distant-match-test
  (let [emoji-prefix (apply str (repeat 20 "🚀"))
        target "unique recovery anchor target phrase"
        long-doc (str (apply str (repeat 1400 "x"))
                      " " emoji-prefix " " target " " emoji-prefix " tail")
        res (recovery/propose-candidates
             long-doc
             {:path "long.txt"
              :span {:exact target :match_mode :raw_markdown}})
        top (first (:candidates (:value res)))
        exact (get-in top [:span :exact])
        prefix (get-in top [:span :prefix])
        suffix (get-in top [:span :suffix])]
    (is (result/ok? res))
    (is (some? top))
    (is (= target exact))
    (doseq [s [exact prefix suffix]]
      (when (some? s)
        (is (not (Character/isHighSurrogate (.charAt ^String s (dec (.length ^String s))))))
        (is (not (Character/isLowSurrogate (.charAt ^String s 0))))))))

(deftest html-element-recovery-minimal-kernel-and-privacy-test
  (let [html-doc (str "<html><body><article id=\"docs\">"
                      "<div class=\"copy-button\">Copy</div>"
                      "<p>Always validate HTML anchor borders carefully.</p>"
                      "</article></body></html>")
        spec {:path "snapshots/docs.html"
              :container {:kind :css
                          :value "article#docs"
                          :exclude [".copy-button"]}
              :span {:exact "Always validate HTML anchor border carefully."
                     :match_mode :rendered_text}}
        res (recovery/propose-candidates html-doc spec)]
    (testing "recovers css via citena.html with minimal-kernel Level 2 hashes and stripped plain-text diff"
      (is (result/ok? res))
      (let [top (first (:candidates (:value res)))]
        (is (some? top))
        (is (= :css (get-in top [:container :kind])))
        (is (= "CssSelector" (get-in top [:container :type])))
        (is (= "article#docs" (get-in top [:container :value])))
        (is (= [".copy-button"] (get-in top [:container :exclude])))
        (is (= (hash/sha256-string "Always validate HTML anchor borders carefully.")
               (get-in top [:hashes :container_exact_sha256])))
        (is (= (hash/container-norm-sha256 :css "Always validate HTML anchor borders carefully.")
               (get-in top [:hashes :container_norm_sha256])))
        (is (= :rendered_text (get-in top [:span :match_mode])))
        (is (= "TextQuoteSelector" (get-in top [:span :type])))
        (is (not (string/includes? (get-in top [:diff :diff]) "<article")))))

    (testing "rejects match_mode :raw_markdown on html_element recovery"
      (let [bad (recovery/propose-candidates
                 html-doc
                 (assoc-in spec [:span :match_mode] :raw_markdown))]
        (is (result/err? bad))
        (is (= :anchor/invalid-match-mode (-> bad :errors first :code)))))

    (testing "respects citena.privacy redaction on private html_element witness"
      (let [excerpt-placeholder (:redacted_excerpt_placeholder (defaults/section :privacy))
            priv-res (recovery/propose-candidates
                      html-doc
                      (assoc spec
                             :path "private/page.html"
                             :witness {:witness_id "w-priv-html"
                                       :kind :web_doc
                                       :url "https://internal.example/page"
                                       :private true}))
            top (first (:candidates (:value priv-res)))]
        (is (result/ok? priv-res))
        (is (true? (:redacted top)))
        (is (= excerpt-placeholder (get-in top [:span :exact])))
        (is (= excerpt-placeholder (get-in top [:diff :diff])))
        (is (not (string/includes? (pr-str priv-res) "private/page.html")))))))
