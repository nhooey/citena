(ns citena.html-test
  (:require
   [citena.anchor :as anchor]
   [citena.drift :as drift]
   [citena.html :as html]
   [citena.result :as result]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(deftest css-selector-subset-validation-test
  (testing "accepts deterministic standard CSS selector subset shared with Rust scraper"
    (doseq [sel ["article"
                 "#main-content"
                 ".docs-body"
                 "main > article.docs"
                 "article.docs > section#api"
                 "h2 + p"
                 "h2 ~ p.lead"
                 "ul > li:first-child"
                 "ul > li:last-child"
                 "div > p:only-child"
                 "section > p:first-of-type"
                 "section > p:last-of-type"
                 "section > p:only-of-type"
                 "tr:nth-child(2n+1)"
                 "tr:nth-last-child(odd)"
                 "p:nth-of-type(2)"
                 "p:nth-last-of-type(even)"
                 "div:empty"
                 ":root"
                 "a[href]"
                 "a[href=\"https://example.org\"]"
                 "a[href^=\"/docs\"]"
                 "a[href$=\".html\"]"
                 "a[href*=\"guide\"]"
                 "p[lang|=\"en\"]"
                 "div[data-role=note]"
                 "div[data-x=\"a]b:c,d\"]"
                 "a[href='https://example.org/a,b:c]d']"
                 "#foo\\:bar"
                 ".a\\:b"
                 "article :not(.copy-button)"
                 ".copy-button, nav.toc, .last-updated, time"]]
      (let [res (html/validate-css-selector sel)]
        (is (result/ok? res) (str "Expected valid selector: " sel)))))

  (testing "resolves elements using CSS escapes and quoted attribute values with ], :, ,"
    (let [doc (str "<html><body>"
                   "<div id=\"foo:bar\"><p>Escaped ID</p></div>"
                   "<div class=\"a:b\"><p>Escaped class</p></div>"
                   "<div data-x=\"a]b:c,d\"><p>Quoted punctuation</p></div>"
                   "</body></html>")]
      (is (= "Escaped ID"
             (-> (html/resolve-container doc {:kind :html_element :selector "#foo\\:bar"})
                 :value :rendered-text)))
      (is (= "Escaped class"
             (-> (html/resolve-container doc {:kind :html_element :selector ".a\\:b"})
                 :value :rendered-text)))
      (is (= "Quoted punctuation"
             (-> (html/resolve-container doc {:kind :html_element :selector "div[data-x=\"a]b:c,d\"]"})
                 :value :rendered-text)))))

  (testing "rejects jsoup-proprietary, regex, pseudo-element, and malformed selectors"
    (doseq [bad [""
                 "   "
                 "p:contains(hello)"
                 "p:containsOwn(hello)"
                 "script:containsData(foo)"
                 "p:containsWholeText(hello)"
                 "p:containsWholeOwnText(hello)"
                 "p:matches(^foo.*)"
                 "p:matchesOwn(^foo.*)"
                 "p:matchesWholeText(.*)"
                 "p:matchesWholeOwnText(.*)"
                 "section:has(p)"
                 "p:is(.a)"
                 "p:where(.a)"
                 "p:lang(en)"
                 "li:lt(3)"
                 "li:gt(1)"
                 "li:eq(0)"
                 "p:matchText"
                 "p::before"
                 "p::after"
                 "p:before"
                 "p:after"
                 "a:hover"
                 "input:checked"
                 "p:first-child(1)"
                 "p:not()"
                 "p:nth-child(foo)"
                 "div[data-x!=foo]"
                 "div[^data-]"
                 "div[class~=word]"
                 "div[class~=foo.*]"
                 "div[data-id=123]"
                 "a[href=https://example.org]"
                 "div[data-x=foo bar]"
                 "div[data-x=foo]bar]"
                 "div[data-x=foo)bar]"
                 "div[data-x=\"line1\nline2\"]"
                 "div[data-x=\"line1\rline2\"]"
                 "div[data-x=\"line1\fline2\"]"
                 "p:CONTAINS(hello)"
                 "section:HAS(p)"
                 "p:MATCHES(.*)"
                 "p:\\63ontains(hello)"
                 "div:not(:not(p))"
                 "li:nth-child(2n+1 of .item)"
                 "/* comment */ div"
                 "ns|div"
                 "*|div"
                 "|div"
                 "div >"
                 "> div"
                 "div, "
                 ", div"
                 "div..a"
                 "div[unclosed"]]
      (let [res (html/validate-css-selector bad)]
        (is (result/err? res) (str "Expected rejected selector: " (pr-str bad)))
        (is (= :anchor/invalid-container (-> res :errors first :code))
            (str "Expected :anchor/invalid-container for: " (pr-str bad)))))))

(deftest html-selection-ambiguity-and-pruning-test
  (let [doc (str "<!doctype html><html><head><title>Doc</title></head><body>"
                 "<nav>Site Nav</nav>"
                 "<article class=\"card\"><p>First card.</p></article>"
                 "<article class=\"card\"><div class=\"copy-button\">Copy</div>"
                 "<p>Second card.</p>"
                 "<nav class=\"toc\">TOC</nav>"
                 "<time>Updated 2m ago</time>"
                 "<script>console.log('noise')</script>"
                 "<style>.x { color: red; }</style>"
                 "<noscript>Enable JS</noscript>"
                 "<template><p>Template hidden</p></template>"
                 "<!-- html comment -->"
                 "</article>"
                 "</body></html>")]
    (testing "zero matches returns :anchor/missing-container"
      (let [res (html/resolve-container doc {:kind :html_element :selector "section#absent"})]
        (is (result/err? res))
        (is (= :anchor/missing-container (-> res :errors first :code)))))

    (testing "multiple matches without occurrence returns :anchor/ambiguous-container with candidates"
      (let [res (html/resolve-container doc {:kind :html_element :selector "article.card"})]
        (is (result/err? res))
        (is (= :anchor/ambiguous-container (-> res :errors first :code)))
        (is (= 2 (count (-> res :errors first :candidates))))))

    (testing "out-of-range occurrence returns :anchor/missing-container"
      (let [res (html/resolve-container doc {:kind :html_element :selector "article.card" :occurrence 3})]
        (is (result/err? res))
        (is (= :anchor/missing-container (-> res :errors first :code)))))

    (testing "selects occurrence 2, strips non-content tags, comments, and exclude widgets"
      (let [res (html/resolve-container
                 doc
                 {:kind :html_element
                  :selector "article.card"
                  :exclude [".copy-button" "nav.toc" ".missing-widget" "time"]
                  :occurrence 2})]
        (is (result/ok? res))
        (let [node (:value res)]
          (is (= "Second card." (:rendered-text node)))
          (is (= "Second card." (:text node)))
          (is (= [{:selector ".copy-button" :matches 1}
                  {:selector "nav.toc" :matches 1}
                  {:selector ".missing-widget" :matches 0}
                  {:selector "time" :matches 1}]
                 (:exclude-counts node))))))

    (testing "exclude matching the selected container root fails closed with :anchor/invalid-container"
      (let [res (html/resolve-container
                 doc
                 {:kind :html_element
                  :selector "article.card"
                  :exclude ["article.card"]
                  :occurrence 1})]
        (is (result/err? res))
        (is (= :anchor/invalid-container (-> res :errors first :code)))))

    (testing "pruning to empty or whitespace-only kernel fails closed with :anchor/invalid-container"
      (let [res (html/resolve-container
                 doc
                 {:kind :html_element
                  :selector "article.card"
                  :exclude ["p"]
                  :occurrence 1})]
        (is (result/err? res))
        (is (= :anchor/invalid-container (-> res :errors first :code)))))

    (testing "sibling exclude selectors are order-independent (collected against intact cloned subtree)"
      (let [sibling-html (str "<section id=\"s\">"
                              "<div class=\"banner\">Banner</div>"
                              "<div class=\"banner + .note\">"
                              "<p class=\"note\">Adjacent note</p>"
                              "</div>"
                              "<p class=\"keep\">Keep me.</p>"
                              "</section>")
            r1 (html/resolve-container sibling-html
                                       {:kind :html_element
                                        :selector "section#s"
                                        :exclude [".banner" ".banner + div"]})
            r2 (html/resolve-container sibling-html
                                       {:kind :html_element
                                        :selector "section#s"
                                        :exclude [".banner + div" ".banner"]})]
        (is (result/ok? r1))
        (is (result/ok? r2))
        (is (= "Keep me." (:rendered-text (:value r1))))
        (is (= (:rendered-text (:value r1)) (:rendered-text (:value r2))))))))

(deftest normative-html-plain-text-walker-test
  (testing "separates blocks, flattens wrappers and inlines, formats lists, tables, br, and pre"
    (let [rich-html
          (str "<main id=\"doc\">"
               "  <div class=\"wrapper\">"
               "    <section class=\"inner\">"
               "      <h1>  API Reference  </h1>"
               "      <p>First <strong>bold</strong> and <a href=\"/x\">linked</a><br>line two.</p>"
               "      <p>Second <code>inline</code> paragraph.</p>"
               "    </section>"
               "  </div>"
               "  <ul>"
               "    <li>Item alpha</li>"
               "    <li>Item beta</li>"
               "  </ul>"
               "  <table>"
               "    <thead><tr><th> Name </th><th> Stage </th></tr></thead>"
               "    <tbody>"
               "      <tr><td>shell</td><td>stable</td></tr>"
               "      <tr><td>hooks</td><td>beta</td></tr>"
               "    </tbody>"
               "  </table>"
               "  <blockquote><p>Quoted wisdom.</p></blockquote>"
               "  <pre><code>  fn main() {\n    println!(\"ok\");\n  }\n</code></pre>"
               "</main>")
          res (html/resolve-container rich-html {:kind :html_element :selector "main#doc"})
          expected (str "API Reference\n\n"
                        "First bold and linked\nline two.\n\n"
                        "Second inline paragraph.\n\n"
                        "Item alpha\nItem beta\n\n"
                        "Name | Stage\nshell | stable\nhooks | beta\n\n"
                        "Quoted wisdom.\n\n"
                        "  fn main() {\n    println!(\"ok\");\n  }")]
      (is (result/ok? res))
      (is (= expected (:rendered-text (:value res))))))

  (testing "direct thead/tbody/tfoot selection joins tr rows with single newline matching table"
    (let [tbl-html (str "<table>"
                        "<thead><tr><th>Key</th><th>Val</th></tr></thead>"
                        "<tbody><tr><td>a</td><td>1</td></tr><tr><td>b</td><td>2</td></tr></tbody>"
                        "<tfoot><tr><td>total</td><td>2</td></tr></tfoot>"
                        "</table>")
          r-head (html/resolve-container tbl-html {:kind :html_element :selector "thead"})
          r-body (html/resolve-container tbl-html {:kind :html_element :selector "tbody"})
          r-foot (html/resolve-container tbl-html {:kind :html_element :selector "tfoot"})]
      (is (result/ok? r-head))
      (is (result/ok? r-body))
      (is (result/ok? r-foot))
      (is (= "Key | Val" (:rendered-text (:value r-head))))
      (is (= "a | 1\nb | 2" (:rendered-text (:value r-body))))
      (is (= "total | 2" (:rendered-text (:value r-foot))))))

  (testing "enforces limits.max_ast_nodes"
    (let [many-nodes (str "<div id=\"big\">" (apply str (repeat 40 "<p>x</p>")) "</div>")
          res (html/resolve-container many-nodes
                                      {:kind :html_element :selector "div#big"}
                                      {:max-ast-nodes 20})]
      (is (result/err? res))
      (is (= :html/ast-too-large (-> res :errors first :code))))))

(defspec html-markup-churn-and-excluded-widgets-preserve-level2-digests 40
  (prop/for-all [cls-a (gen/fmap #(str "css-" %) (gen/not-empty gen/string-alphanumeric))
                 cls-b (gen/fmap #(str "css-" %) (gen/not-empty gen/string-alphanumeric))
                 nonce (gen/not-empty gen/string-alphanumeric)
                 footer-min (gen/choose 1 59)
                 wrap-extra? gen/boolean
                 wrap-span? gen/boolean]
                (let [base-html (str "<!doctype html><html><head><meta name=\"csrf-token\" content=\"tok0\"></head>"
                                     "<body><header>Nav v1</header>"
                                     "<article id=\"spec\">"
                                     "<div class=\"copy-button\">Copy v1</div>"
                                     "<p>First paragraph of the spec.</p>"
                                     "<p>Second paragraph continues the claim.</p>"
                                     "<time class=\"last-updated\">Updated 1m ago</time>"
                                     "</article>"
                                     "<footer>Footer 1m</footer></body></html>")
                      inner-p1 (if wrap-span?
                                 (str "<p class=\"" cls-a "\" data-hash=\"" nonce "\"><span>First paragraph</span> of the spec.</p>")
                                 (str "<p class=\"" cls-a "\" data-hash=\"" nonce "\">First paragraph of the spec.</p>"))
                      inner-p2 (str "<p class=\"" cls-b "\">Second paragraph continues the claim.</p>")
                      body-inner (if wrap-extra?
                                   (str "<section data-wrap=\"1\"><div class=\"" cls-a "\">" inner-p1 "</div></section>"
                                        "<div class=\"" cls-b "\">" inner-p2 "</div>")
                                   (str inner-p1 "\n      " inner-p2))
                      mutated-html (str "<!doctype html><html><head><meta name=\"csrf-token\" content=\"" nonce "\">"
                                        "<script>window.__DATA__ = '" nonce "';</script></head>"
                                        "<body><header>Nav v2 " nonce "</header>"
                                        "<article id=\"spec\" class=\"" cls-a "\" data-rev=\"" nonce "\">"
                                        "<!-- mutated comment " nonce " -->"
                                        "<style>.x { content: '" nonce "'; }</style>"
                                        "<div class=\"copy-button\">Copied " nonce "</div>"
                                        body-inner
                                        "<time class=\"last-updated\">Updated " footer-min "m ago</time>"
                                        "<noscript>turn on js " nonce "</noscript>"
                                        "<template><p>hidden " nonce "</p></template>"
                                        "</article>"
                                        "<footer>Footer " footer-min "m</footer></body></html>")
                      spec {:container {:kind :html_element
                                        :selector "article#spec"
                                        :exclude [".copy-button" ".last-updated" "time"]}
                            :span {:exact "First paragraph of the spec.\n\nSecond paragraph continues the claim."
                                   :match_mode :rendered_text}}
                      r1 (anchor/resolve-anchor base-html spec)
                      r2 (anchor/resolve-anchor mutated-html spec)
                      h1 (get-in r1 [:value :hashes])
                      h2 (get-in r2 [:value :hashes])
                      ev (drift/evaluate-citation
                          {:source_id "web-spec"
                           :mode :cite
                           :container (:container spec)
                           :span (:span spec)
                           :hashes h1}
                          nil
                          (fn [_ _ _] mutated-html)
                          {:strict? true})]
                  (and (result/ok? r1)
                       (result/ok? r2)
                       (not= (:file_sha256 h1) (:file_sha256 h2))
                       (= (:container_exact_sha256 h1) (:container_exact_sha256 h2))
                       (= (:container_norm_sha256 h1) (:container_norm_sha256 h2))
                       (= (:quote_sha256 h1) (:quote_sha256 h2))
                       (= :ambient-update (:status ev))
                       (false? (:failed ev))))))
