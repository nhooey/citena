(ns citena.routes-test
  (:require
   [cheshire.core :as json]
   [citena.api :as api]
   [citena.cli :as cli]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.routes :as routes]
   [citena.schema :as schema]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(deftest shipped-routes-resolution-test
  (testing "all shipped GitHub/raw routes resolve to expected canonical providers and target parameters"
    (let [blob-res (api/route-url "https://github.com/org/repo/blob/main/docs/guide.md")
          raw-res (api/route-url "https://raw.githubusercontent.com/org/repo/v1.0/src/core.clj")
          issue-res (api/route-url "https://github.com/org/repo/issues/42")
          pr-res (api/route-url "https://github.com/org/repo/pull/99")
          ci-res (api/route-url "https://github.com/org/repo/actions/runs/123456")
          web-res (api/route-url "https://example.org/docs/intro")]
      (is (result/ok? blob-res))
      (is (= "github-blob" (get-in blob-res [:value :route_id])))
      (is (= :shipped (get-in blob-res [:value :layer])))
      (is (= "git_file" (get-in blob-res [:value :provider])))
      (is (= :vcs_file (get-in blob-res [:value :witness_kind])))
      (is (= {"repo" "https://github.com/org/repo.git"
              "ref" "main"
              "path" "docs/guide.md"}
             (get-in blob-res [:value :target])))
      (is (= "https://github.com/org/repo/blob/main/docs/guide.md"
             (get-in blob-res [:value :presentation_url])))

      (is (result/ok? raw-res))
      (is (= "github-raw" (get-in raw-res [:value :route_id])))
      (is (= "git_file" (get-in raw-res [:value :provider])))
      (is (= {"repo" "https://github.com/org/repo.git"
              "ref" "v1.0"
              "path" "src/core.clj"}
             (get-in raw-res [:value :target])))

      (is (result/ok? issue-res))
      (is (= "github-issue" (get-in issue-res [:value :route_id])))
      (is (= "github_issue" (get-in issue-res [:value :provider])))
      (is (= {"repo" "org/repo" "number" "42"}
             (get-in issue-res [:value :target])))

      (is (result/ok? pr-res))
      (is (= "github-pr" (get-in pr-res [:value :route_id])))
      (is (= "github_pr" (get-in pr-res [:value :provider])))
      (is (= {"repo" "org/repo" "number" "99"}
             (get-in pr-res [:value :target])))

      (is (result/ok? ci-res))
      (is (= "github-ci-run" (get-in ci-res [:value :route_id])))
      (is (= "github_actions" (get-in ci-res [:value :provider])))
      (is (= {"repo" "org/repo" "run_id" "123456"}
             (get-in ci-res [:value :target])))

      (is (result/ok? web-res))
      (is (= "web-doc-fallback" (get-in web-res [:value :route_id])))
      (is (= "web_doc" (get-in web-res [:value :provider])))
      (is (= {"url" "https://example.org/docs/intro"}
             (get-in web-res [:value :target])))))

  (testing "case-insensitive host matching and root URL fallback"
    (let [upper-res (api/route-url "https://GitHub.COM/Org/Repo/issues/7")
          root-res (api/route-url "http://example.org/")]
      (is (result/ok? upper-res))
      (is (= "github-issue" (get-in upper-res [:value :route_id])))
      (is (result/ok? root-res))
      (is (= "web-doc-fallback" (get-in root-res [:value :route_id]))))))

(deftest layered-precedence-and-docs-site-projection-test
  (let [user-routes {:ghe-blob {:schemes [:https]
                                :host "*.ghe.example.com"
                                :path "/{owner}/{repo}/blob/{ref}/{*path}"
                                :provider "git_file"
                                :witness_kind :vcs_file
                                :target {:repo "https://{host}/{owner}/{repo}.git"
                                         :ref "{ref}"
                                         :path "{path}"}}
                     :vendor-docs {:schemes [:https]
                                   :host "docs.vendor.com"
                                   :path "/{*slug}"
                                   :provider "web_doc"
                                   :witness_kind :web_doc
                                   :target {:url "{presentation_url}"}}}
        project-routes {:vendor-docs {:schemes [:https]
                                      :host "docs.vendor.com"
                                      :path "/{*slug}"
                                      :provider "git_file"
                                      :witness_kind :vcs_file
                                      :target {:repo "https://github.com/vendor/docs.git"
                                               :path "content/{slug}.md"}}}]
    (testing "project docs-site route shadows user and shipped routes and preserves presentation_url"
      (let [res (api/route-url "https://docs.vendor.com/guides/getting-started"
                               {:user-routes user-routes
                                :project-routes project-routes})]
        (is (result/ok? res))
        (is (= "vendor-docs" (get-in res [:value :route_id])))
        (is (= :project (get-in res [:value :layer])))
        (is (= "git_file" (get-in res [:value :provider])))
        (is (= "https://docs.vendor.com/guides/getting-started"
               (get-in res [:value :presentation_url])))
        (is (= {"repo" "https://github.com/vendor/docs.git"
                "path" "content/guides/getting-started.md"}
               (get-in res [:value :target])))))

    (testing "user suffix wildcard host matches subdomain and rejects bare domain or suffix spoofing"
      (let [ok-sub (api/route-url "https://eng.ghe.example.com/team/app/blob/main/README.md"
                                  {:user-routes user-routes})
            bare (api/route-url "https://ghe.example.com/team/app/blob/main/README.md"
                                {:user-routes user-routes})
            spoof (api/route-url "https://evil-ghe.example.com/team/app/blob/main/README.md"
                                 {:user-routes user-routes})]
        (is (result/ok? ok-sub))
        (is (= "ghe-blob" (get-in ok-sub [:value :route_id])))
        (is (= :user (get-in ok-sub [:value :layer])))
        (is (= "web-doc-fallback" (get-in bare [:value :route_id])))
        (is (= "web-doc-fallback" (get-in spoof [:value :route_id])))))

    (testing "query parameter bindings capture and filter deterministically"
      (let [q-routes {:issue-tab {:schemes [:https]
                                  :host "tracker.example.com"
                                  :path "/ticket/{id}"
                                  :query {:tab "comments" :rev "{rev}"}
                                  :provider "github_issue"
                                  :target {:id "{id}" :rev "{rev}"}}}
            matched (api/route-url "https://tracker.example.com/ticket/42?tab=comments&rev=abc1234"
                                   {:project-routes q-routes})
            unmatched (api/route-url "https://tracker.example.com/ticket/42?tab=history&rev=abc1234"
                                     {:project-routes q-routes})]
        (is (= "issue-tab" (get-in matched [:value :route_id])))
        (is (= {"id" "42" "rev" "abc1234"} (get-in matched [:value :target])))
        (is (= "web-doc-fallback" (get-in unmatched [:value :route_id])))))))

(deftest path-traversal-and-separator-smuggling-rejection-test
  (testing "encoded and literal path traversal and %2F/%5C separator smuggling are rejected fail-closed"
    (doseq [bad-url ["https://docs.vendor.com/../secret"
                     "https://docs.vendor.com/guides/%2E%2E/secret"
                     "https://docs.vendor.com/guides/%2e%2e/secret"
                     "https://docs.vendor.com/guides/.%2e/secret"
                     "https://docs.vendor.com/guides/%2e/secret"
                     "https://docs.vendor.com/guides/a%2Fb"
                     "https://docs.vendor.com/guides/a%2fb"
                     "https://docs.vendor.com/guides/a%5Cb"]]
      (let [res (api/route-url bad-url)]
        (is (result/err? res) (str "Expected failure for " bad-url))
        (is (= :routes/path-traversal (-> res :errors first :code))
            (str "Expected :routes/path-traversal for " bad-url))))

    (doseq [bad-url ["https://docs.vendor.com/guides/%00null"
                     "https://docs.vendor.com/guides/%ZZ"
                     "https://docs.vendor.com/guides/%2"
                     "not-a-url"]]
      (let [res (api/route-url bad-url)]
        (is (result/err? res) (str "Expected failure for " bad-url))))))

(deftest route-template-validation-rejection-test
  (testing "rejects non-trailing {*var}, duplicate variables, malformed braces, unknown target vars, and unknown schema keys"
    (let [non-trailing (routes/compile-route-rule "r1" {:host "example.com"
                                                        :path "/{*a}/tail"
                                                        :provider "git_file"})
          dup-var (routes/compile-route-rule "r2" {:host "example.com"
                                                   :path "/{id}/items/{id}"
                                                   :provider "git_file"})
          bad-brace (routes/compile-route-rule "r3" {:host "example.com"
                                                     :path "/prefix{var}"
                                                     :provider "git_file"})
          bad-host (routes/compile-route-rule "r4" {:host "a.*.example.com"
                                                    :path "/{id}"
                                                    :provider "git_file"})
          unknown-target-var (routes/compile-route-rule "r5" {:host "example.com"
                                                              :path "/{id}"
                                                              :provider "git_file"
                                                              :target {:repo "{missing}"}})
          extra-key (routes/compile-route-rule "r6" {:host "example.com"
                                                     :path "/{id}"
                                                     :provider "git_file"
                                                     :unknown_key true})]
      (is (= :routes/non-trailing-wildcard (-> non-trailing :errors first :code)))
      (is (= :routes/duplicate-variable (-> dup-var :errors first :code)))
      (is (= :routes/malformed-template (-> bad-brace :errors first :code)))
      (is (= :routes/malformed-template (-> bad-host :errors first :code)))
      (is (= :routes/unknown-template-var (-> unknown-target-var :errors first :code)))
      (is (result/err? extra-key))
      (is (result/err? (defaults/validate-override
                        {:routes {:r7 {:host "example.com"
                                       :path "/{id}"
                                       :provider "git_file"
                                       :unknown_key true}}}))))))

(deftest private-route-redaction-and-cli-route-test
  (let [priv-routes {:internal-docs {:schemes [:https]
                                     :host "docs.internal.corp"
                                     :path "/{*slug}"
                                     :provider "git_file"
                                     :private true
                                     :target {:repo "https://git.internal.corp/docs.git"
                                              :path "docs/{slug}.md"}}}]
    (testing "private route is redacted by default and exposed with :show-private true"
      (let [redacted (api/route-url "https://docs.internal.corp/secret/plan"
                                    {:project-routes priv-routes})
            shown (api/route-url "https://docs.internal.corp/secret/plan"
                                 {:project-routes priv-routes
                                  :show-private true})]
        (is (result/ok? redacted))
        (is (true? (get-in redacted [:value :redacted])))
        (is (not (string/includes? (pr-str (:value redacted)) "internal.corp")))
        (is (not (string/includes? (pr-str (:value redacted)) "secret/plan")))
        (is (result/ok? shown))
        (is (nil? (get-in shown [:value :redacted])))
        (is (= "docs/secret/plan.md" (get-in shown [:value :target "path"])))))

    (testing "CLI citena route works offline in human and JSON modes"
      (let [human-resp (cli/run-cli ["route" "https://github.com/org/repo/issues/42"])
            json-resp (cli/run-cli ["route" "https://github.com/org/repo/issues/42" "--format" "json"])
            parsed (json/parse-string (:out json-resp) true)
            bad-resp (cli/run-cli ["route" "https://github.com/org/repo/blob/main/%2E%2E/secret" "--format" "json"])]
        (is (= 0 (:exit human-resp)))
        (is (string/includes? (:out human-resp) "route: github-issue (layer=shipped)"))
        (is (= 0 (:exit json-resp)))
        (is (= "github-issue" (:route_id parsed)))
        (is (= "github_issue" (:provider parsed)))
        (is (= 2 (:exit bad-resp)))))))

(defspec route-specificity-order-is-insertion-order-independent 50
  (prop/for-all [slug (gen/not-empty gen/string-alphanumeric)
                 perm-seed (gen/choose 0 1000)]
                (let [rules [["r-shipped-wild" {:host "*" :path "/{*rest}" :provider "web_doc" :layer :shipped}]
                             ["r-shipped-exact" {:host "docs.example.com" :path "/guide/{slug}" :provider "git_file" :layer :shipped}]
                             ["r-user-suffix" {:host "*.example.com" :path "/guide/{slug}" :provider "git_file" :layer :user}]
                             ["r-project-lit" {:host "docs.example.com" :path "/guide/{slug}" :provider "git_file" :layer :project}]
                             ["r-project-wild" {:host "docs.example.com" :path "/{*rest}" :provider "web_doc" :layer :project}]]
                      rng (java.util.Random. (long perm-seed))
                      shuffled (let [al (java.util.ArrayList. ^java.util.Collection rules)]
                                 (java.util.Collections/shuffle al rng)
                                 (into (array-map) (seq al)))
                      url (str "https://docs.example.com/guide/" slug)
                      r1 (routes/match-url (into (array-map) rules) url)
                      r2 (routes/match-url shuffled url)]
                  (and (result/ok? r1)
                       (result/ok? r2)
                       (= (:value r1) (:value r2))
                       (= "r-project-lit" (get-in r1 [:value :route_id]))
                       (= :project (get-in r1 [:value :layer]))))))

(deftest routes-schema-validation-test
  (is (result/ok? (schema/validate :citena/RouteTable
                                   {:schema_version 1
                                    :routes {"github-blob" {:schemes [:https]
                                                            :host "github.com"
                                                            :path "/{owner}/{repo}/blob/{ref}/{*path}"
                                                            :provider "git_file"
                                                            :witness_kind :vcs_file
                                                            :layer :shipped}
                                             "github-issue-comment" {:schemes [:https]
                                                                     :host "github.com"
                                                                     :path "/{owner}/{repo}/issues/{number}"
                                                                     :fragment "issuecomment-{comment_id}"
                                                                     :provider "github_issue_comment"
                                                                     :witness_kind :discussion
                                                                     :layer :shipped}}}))))

(deftest fragment-routing-and-specificity-test
  (testing "shipped GitHub #issuecomment-<id> routes rank above bare github-issue and github-pr routes"
    (let [issue-comment (api/route-url "https://github.com/org/repo/issues/42#issuecomment-1001")
          pr-comment (api/route-url "https://github.com/org/repo/pull/99#issuecomment-2002")
          bare-issue (api/route-url "https://github.com/org/repo/issues/42")
          other-frag (api/route-url "https://github.com/org/repo/issues/42#event-999")]
      (is (result/ok? issue-comment))
      (is (= "github-issue-comment" (get-in issue-comment [:value :route_id])))
      (is (= "github_issue_comment" (get-in issue-comment [:value :provider])))
      (is (= :discussion (get-in issue-comment [:value :witness_kind])))
      (is (= {"repo" "org/repo" "number" "42" "comment_id" "1001"}
             (get-in issue-comment [:value :target])))
      (is (= "https://github.com/org/repo/issues/42#issuecomment-1001"
             (get-in issue-comment [:value :presentation_url])))

      (is (result/ok? pr-comment))
      (is (= "github-pr-comment" (get-in pr-comment [:value :route_id])))
      (is (= "github_pr_comment" (get-in pr-comment [:value :provider])))
      (is (= :change_request (get-in pr-comment [:value :witness_kind])))
      (is (= {"repo" "org/repo" "number" "99" "comment_id" "2002"}
             (get-in pr-comment [:value :target])))

      (is (result/ok? bare-issue))
      (is (= "github-issue" (get-in bare-issue [:value :route_id])))
      (is (result/ok? other-frag))
      (is (= "github-issue" (get-in other-frag [:value :route_id])))))

  (testing "custom YAML GitLab #note_<id> route matches with higher specificity than bare GitLab MR route"
    (let [gl-routes {:gitlab-mr {:schemes [:https]
                                 :host "gitlab.example.org"
                                 :path "/{group}/{project}/-/merge_requests/{number}"
                                 :provider "gitlab_mr"
                                 :witness_kind :change_request
                                 :target {:repo "{group}/{project}"
                                          :number "{number}"}}
                     :gitlab-mr-note {:schemes [:https]
                                      :host "gitlab.example.org"
                                      :path "/{group}/{project}/-/merge_requests/{number}"
                                      :fragment "note_{comment_id}"
                                      :provider "gitlab_mr_note"
                                      :witness_kind :change_request
                                      :target {:repo "{group}/{project}"
                                               :number "{number}"
                                               :comment_id "{comment_id}"}}}
          note-res (api/route-url "https://gitlab.example.org/team/app/-/merge_requests/17#note_5544"
                                  {:user-routes gl-routes})
          bare-res (api/route-url "https://gitlab.example.org/team/app/-/merge_requests/17"
                                  {:user-routes gl-routes})]
      (is (result/ok? note-res))
      (is (= "gitlab-mr-note" (get-in note-res [:value :route_id])))
      (is (= "gitlab_mr_note" (get-in note-res [:value :provider])))
      (is (= {"repo" "team/app" "number" "17" "comment_id" "5544"}
             (get-in note-res [:value :target])))
      (is (result/ok? bare-res))
      (is (= "gitlab-mr" (get-in bare-res [:value :route_id])))))

  (testing "rejects malformed, traversal, percent-smuggled, and control-char URL fragments fail-closed"
    (doseq [bad-url ["https://github.com/org/repo/issues/42#issuecomment-1%2F2"
                     "https://github.com/org/repo/issues/42#issuecomment-1%5C2"
                     "https://github.com/org/repo/issues/42#../secret"
                     "https://github.com/org/repo/issues/42#%2E%2E"
                     "https://github.com/org/repo/issues/42#%2e"]]
      (let [res (api/route-url bad-url)]
        (is (result/err? res) (str "Expected failure for " bad-url))
        (is (= :routes/path-traversal (-> res :errors first :code))
            (str "Expected :routes/path-traversal for " bad-url))))

    (doseq [bad-url ["https://github.com/org/repo/issues/42#issuecomment-%00"
                     "https://github.com/org/repo/issues/42#issuecomment-%0a"
                     "https://github.com/org/repo/issues/42#issuecomment-%ZZ"
                     "https://github.com/org/repo/issues/42#issuecomment-%2"]]
      (let [res (api/route-url bad-url)]
        (is (result/err? res) (str "Expected failure for " bad-url)))))

  (testing "rejects duplicate vars across path/fragment, adjacent fragment vars, and invalid fragment templates"
    (let [dup-frag (routes/compile-route-rule "dup" {:host "github.com"
                                                     :path "/{owner}/{repo}/issues/{id}"
                                                     :fragment "issuecomment-{id}"
                                                     :provider "github_issue_comment"})
          adj-frag (routes/compile-route-rule "adj" {:host "github.com"
                                                     :path "/{owner}/{repo}/issues/{number}"
                                                     :fragment "{a}{b}"
                                                     :provider "github_issue_comment"})
          hash-frag (routes/compile-route-rule "hash" {:host "github.com"
                                                       :path "/{owner}/{repo}/issues/{number}"
                                                       :fragment "#issuecomment-{comment_id}"
                                                       :provider "github_issue_comment"})
          slash-frag (routes/compile-route-rule "slash" {:host "github.com"
                                                         :path "/{owner}/{repo}/issues/{number}"
                                                         :fragment "a/b-{comment_id}"
                                                         :provider "github_issue_comment"})]
      (is (= :routes/duplicate-variable (-> dup-frag :errors first :code)))
      (is (= :routes/malformed-template (-> adj-frag :errors first :code)))
      (is (= :routes/malformed-template (-> hash-frag :errors first :code)))
      (is (= :routes/malformed-template (-> slash-frag :errors first :code))))))
