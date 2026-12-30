(ns citena.provider-test
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.graph :as graph]
   [citena.privacy :as privacy]
   [citena.provider :as provider]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]))

(def ^:private sha-a (str "sha256:" (apply str (repeat 64 "a"))))
(def ^:private sha-b (str "sha256:" (apply str (repeat 64 "b"))))

(deftest attestation-tier-ordering-and-validation-test
  (testing "four canonical attestation tiers are strictly ordered"
    (is (= [:local_claimed :local_reproducible :ci_logged :ci_signed]
           provider/attestation-tiers))
    (is (< (provider/attestation-rank :local_claimed)
           (provider/attestation-rank :local_reproducible)
           (provider/attestation-rank :ci_logged)
           (provider/attestation-rank :ci_signed)))
    (is (provider/meets-min-attestation? {:tier :ci_signed} :ci_logged))
    (is (provider/meets-min-attestation? {:witness {:attestation {:tier :local_reproducible}}}
                                         :local_reproducible))
    (is (not (provider/meets-min-attestation? {:tier :local_claimed} :local_reproducible)))
    (is (not (provider/meets-min-attestation? nil :local_claimed))))

  (testing "ci_signed attestation requires oidc_issuer or slsa_provenance_sha256"
    (is (result/ok? (schema/validate :citena/Attestation
                                     {:tier :ci_signed
                                      :run_url "https://github.com/org/repo/actions/runs/1"
                                      :workflow "ci.yml"
                                      :commit "0123456789abcdef"
                                      :oidc_issuer "https://token.actions.githubusercontent.com"})))
    (is (result/err? (schema/validate :citena/Attestation
                                      {:tier :ci_signed
                                       :run_url "https://github.com/org/repo/actions/runs/1"
                                       :workflow "ci.yml"
                                       :commit "0123456789abcdef"})))
    (is (result/err? (schema/validate :citena/Attestation
                                      {:tier :unknown_tier
                                       :observed_at "2026-04-01T00:00:00Z"})))
    (is (result/err? (schema/validate :citena/Attestation
                                      {:tier :local_claimed
                                       :observed_at "2026-04-01T00:00:00Z"
                                       :extra_field "disallowed"})))))

(defspec attestation-rank-monotonicity-property 50
  (prop/for-all [i (gen/choose 0 3)
                 j (gen/choose 0 3)]
                (let [ti (nth provider/attestation-tiers i)
                      tj (nth provider/attestation-tiers j)]
                  (and (= (compare i j) (provider/compare-attestation ti tj))
                       (= (>= i j) (provider/meets-min-attestation? ti tj))))))

(deftest declarative-provider-projection-parity-test
  (let [md-body "# Proposal\n\nAll witnesses must hash canonical bytes.\n"
        issue-json (json/generate-string
                    {:number 42
                     :title "Canonical witnesses"
                     :body md-body
                     :html_url "https://github.com/example/repo/issues/42"})
        pr-comment-json (json/generate-string
                         {:id 1001
                          :body md-body})
        git-file-entry {:witness {:witness_id "w-blob"
                                  :kind :vcs_file
                                  :provider "git_file"
                                  :repo "example/repo"
                                  :rev "0123456789abcdef"
                                  :path "docs/proposal.md"
                                  :presentation_url "https://github.com/example/repo/blob/0123456789abcdef/docs/proposal.md"}}
        issue-entry {:witness {:witness_id "w-issue"
                               :kind :discussion
                               :provider "github_issue"
                               :repo "example/repo"
                               :number 42
                               :presentation_url "https://github.com/example/repo/issues/42"}}
        comment-entry {:witness {:witness_id "w-comment"
                                 :kind :change_request
                                 :provider "github_pr_comment"
                                 :repo "example/repo"
                                 :number 99
                                 :comment_id 1001}}
        ci-run-entry {:witness {:witness_id "w-ci"
                                :kind :ci_run
                                :provider "github_actions"
                                :repo "example/repo"
                                :run_id 500}}]
    (testing "github_issue, github_pr_comment, and git_file project to identical 3-level Markdown envelopes without scraping presentation_url"
      (let [blob-proj (provider/project-source git-file-entry md-body)
            issue-proj (provider/project-source issue-entry issue-json)
            comment-proj (provider/project-source comment-entry pr-comment-json)
            selector {:container {:kind :paragraph :heading_path ["Proposal"] :index 0}
                      :span {:exact "hash canonical bytes" :match_mode :raw_markdown}}]
        (is (result/ok? blob-proj))
        (is (result/ok? issue-proj))
        (is (result/ok? comment-proj))
        (is (= "https://github.com/example/repo/issues/42"
               (:presentation_url (:value issue-proj))))
        (is (= "https://github.com/example/repo/pull/99#issuecomment-1001"
               (:presentation_url (:value comment-proj))))
        (let [blob-anchor (anchor/resolve-anchor (:bytes (:value blob-proj)) selector)
              issue-anchor (anchor/resolve-anchor (:bytes (:value issue-proj)) selector)
              comment-anchor (anchor/resolve-anchor (:bytes (:value comment-proj)) selector)]
          (is (result/ok? blob-anchor))
          (is (= (:hashes (:value blob-anchor))
                 (:hashes (:value issue-anchor))))
          (is (= (:hashes (:value blob-anchor))
                 (:hashes (:value comment-anchor)))))))

    (testing "ci_run projects canonical JSON via JCS and formats presentation_url from template"
      (let [ci-json "{\"status\":\"completed\",\"conclusion\":\"success\"}"
            res (provider/project-source ci-run-entry ci-json)]
        (is (result/ok? res))
        (is (= :json (:format (:value res))))
        (is (= "https://github.com/example/repo/actions/runs/500"
               (:presentation_url (:value res))))
        (is (= "{\"conclusion\":\"success\",\"status\":\"completed\"}"
               (:text (:value res))))))

    (testing "sparse declarative provider override via defaults merges cleanly"
      (let [cfg-res (defaults/resolve-config
                     {:providers {:gitlab_issue {:witness_kind :discussion
                                                 :format :json
                                                 :projection {:kind :json_pointer
                                                              :pointer "/description"
                                                              :inner_format :markdown}
                                                 :presentation_url_template "https://gitlab.example.com/{repo}/-/issues/{number}"}}})
            gl-entry {:witness {:witness_id "w-gl"
                                :kind :discussion
                                :provider "gitlab_issue"
                                :repo "group/proj"
                                :number 7}}
            gl-json (json/generate-string {:description md-body})]
        (is (result/ok? cfg-res))
        (let [proj (provider/project-source gl-entry gl-json
                                            {:providers (:providers (:value cfg-res))})]
          (is (result/ok? proj))
          (is (= md-body (:text (:value proj))))
          (is (= "https://gitlab.example.com/group/proj/-/issues/7"
                 (:presentation_url (:value proj)))))))))

(deftest custom-source-providers-and-privacy-redaction-test
  (let [canonical-text "# Internal Spec\n\nSecret invariant holds.\n"
        raw-envelope (json/generate-string {:secret_body canonical-text})
        container {:kind :paragraph :heading_path ["Internal Spec"] :index 0}
        span {:exact "Secret invariant holds." :match_mode :raw_markdown}
        pinned-hashes (:hashes (:value (anchor/resolve-anchor canonical-text {:container container :span span})))
        custom-provider (fn [_source-entry raw-bytes _opts]
                          (let [parsed (json/parse-string (String. ^bytes raw-bytes "UTF-8") true)]
                            (result/ok {:format :markdown
                                        :text (:secret_body parsed)})))
        project {:sources {:schema_version 1
                           :sources {"src-custom" {:path "snapshots/private-envelope.json"
                                                   :container container
                                                   :span span
                                                   :hashes pinned-hashes
                                                   :witness {:witness_id "w-custom"
                                                             :kind :discussion
                                                             :provider "custom_forge"
                                                             :repo "internal/repo"
                                                             :number 11
                                                             :private true
                                                             :presentation_url "https://internal.example.com/repo/issues/11"}}}}
                 :citations {:schema_version 1
                             :citations [{:source_id "src-custom" :mode :cite}]}}]
    (testing "custom :source-providers callback evaluates fresh drift and respects privacy redaction"
      (let [ok-res (api/verify project {:source-store {"src-custom" {"snapshots/private-envelope.json" raw-envelope}}
                                        :source-providers {:custom_forge custom-provider}})
            drifted-envelope (json/generate-string {:secret_body "# Internal Spec\n\nSecret invariant CHANGED.\n"})
            drift-res (api/drift project {:source-store {"src-custom" {"snapshots/private-envelope.json" drifted-envelope}}
                                          :source-providers {:custom_forge custom-provider}})]
        (is (result/ok? ok-res))
        (is (true? (:passed (:value ok-res))))
        (is (= :fresh (get-in ok-res [:value :drift :results 0 :status])))
        (is (result/ok? drift-res))
        (is (= :quote_drift (get-in drift-res [:value :results 0 :status])))
        (is (true? (get-in drift-res [:value :results 0 :redacted])))
        (is (not (string/includes? (pr-str (:value drift-res)) "internal.example.com")))
        (is (not (string/includes? (pr-str (:value drift-res)) "Secret invariant CHANGED")))))))

(deftest graph-code-ref-referential-integrity-test
  (let [git-file-src {:witness {:witness_id "w-probe"
                                :kind :vcs_file
                                :provider "git_file"
                                :repo "https://example.org/r.git"
                                :rev "0123456789abcdef"
                                :path "scripts/probe.clj"}}
        web-src {:witness {:witness_id "w-web"
                           :kind :web_doc
                           :url "https://example.org/doc"}}]
    (testing "accepts code_ref pointing to vcs_file"
      (let [res (graph/validate-graph
                 {:sources {"src-probe" git-file-src
                            "src-exp" {:witness {:witness_id "w-exp"
                                                 :kind :experiment
                                                 :experiment_id "exp-1"
                                                 :observed_at "2026-04-01T00:00:00Z"
                                                 :code_ref {:source_id "src-probe"
                                                            :rev "0123456789abcdef"}}}}}
                 {:strict? true})]
        (is (result/ok? res))))

    (testing "rejects dangling code_ref source_id"
      (let [res (graph/validate-graph
                 {:sources {"src-exp" {:witness {:witness_id "w-exp"
                                                 :kind :experiment
                                                 :experiment_id "exp-1"
                                                 :observed_at "2026-04-01T00:00:00Z"
                                                 :code_ref {:source_id "src-missing"}}}}}
                 {:strict? true})]
        (is (result/err? res))
        (is (some #(= :graph/dangling-code-ref (:code %)) (:errors res)))))

    (testing "rejects code_ref pointing to non-code witness kind"
      (let [res (graph/validate-graph
                 {:sources {"src-web" web-src
                            "src-exp" {:witness {:witness_id "w-exp"
                                                 :kind :experiment
                                                 :experiment_id "exp-1"
                                                 :observed_at "2026-04-01T00:00:00Z"
                                                 :code_ref {:source_id "src-web"}}}}}
                 {:strict? true})]
        (is (result/err? res))
        (is (some #(= :graph/invalid-code-ref-target (:code %)) (:errors res)))))

    (testing "drift/classification-table remains strictly 16 entries and unchanged"
      (is (= 16 (count drift/classification-table)))
      (is (= :fresh (:status (drift/classify-hashes true true true true))))
      (is (= :ambient_update (:status (drift/classify-hashes false true true true))))
      (is (= :context_drift (:status (drift/classify-hashes true false true true))))
      (is (= :quote_drift (:status (drift/classify-hashes true true true false))))
      (is (not= sha-a sha-b)))))

(deftest custom-yaml-forge-and-vcs-provider-traits-test
  (let [custom-providers {:gitlab_mr {:witness_kind :change_request
                                      :format :json
                                      :projection {:kind :json_pointer
                                                   :pointer "/description"
                                                   :inner_format :markdown}
                                      :presentation_url_template "https://gitlab.example.org/{repo}/-/merge_requests/{number}"
                                      :fetch_url_template "https://gitlab.example.org/{repo}/-/merge_requests/{number}"
                                      :snapshot_backed true
                                      :code_ref_target false
                                      :conditional_http true}
                          :jj_file {:witness_kind :vcs_file
                                    :format :markdown
                                    :projection {:kind :raw}
                                    :snapshot_backed true
                                    :code_ref_target true
                                    :conditional_http false}
                          :custom_code_ext {:witness_kind :external
                                            :format :markdown
                                            :projection {:kind :raw}
                                            :snapshot_backed true
                                            :code_ref_target true
                                            :conditional_http false}}
        cfg-res (defaults/resolve-config {:providers custom-providers})
        providers-map (:value (provider/resolve-providers {:providers (:providers (:value cfg-res))}))
        jj-witness {:witness_id "w-jj"
                    :kind :vcs_file
                    :provider "jj_file"
                    :vcs "jj"
                    :rev "klyqmpuxvwz"
                    :path "src/main.rs"}
        mr-witness {:witness_id "w-mr"
                    :kind :change_request
                    :provider "gitlab_mr"
                    :repo "team/app"
                    :number 17
                    :private true}
        ext-code-witness {:witness_id "w-ext-code"
                          :kind :external
                          :provider "custom_code_ext"
                          :id "rev-99"}]
    (is (result/ok? cfg-res))
    (testing "capability traits drive provider URL rendering, graph code_ref_target, drift, and privacy with zero Clojure edits"
      (is (true? (provider/code-ref-target? jj-witness providers-map)))
      (is (true? (provider/code-ref-target? ext-code-witness providers-map)))
      (is (false? (provider/code-ref-target? mr-witness providers-map)))
      (is (true? (provider/conditional-http? mr-witness providers-map)))
      (is (false? (provider/conditional-http? jj-witness providers-map)))
      (is (= "https://gitlab.example.org/team/app/-/merge_requests/17"
             (provider/render-fetch-url mr-witness (get providers-map "gitlab_mr"))))
      ;; Graph accepts custom external provider with code_ref_target: true and rejects gitlab_mr.
      (let [ok-graph (graph/validate-graph
                      {:providers custom-providers
                       :sources {"src-jj" {:witness jj-witness}
                                 "src-ext" {:witness ext-code-witness}
                                 "src-exp-1" {:witness {:witness_id "w-exp-1"
                                                        :kind :experiment
                                                        :experiment_id "e1"
                                                        :observed_at "2026-04-01T00:00:00Z"
                                                        :code_ref {:source_id "src-jj" :rev "klyqmpuxvwz"}}}
                                 "src-exp-2" {:witness {:witness_id "w-exp-2"
                                                        :kind :experiment
                                                        :experiment_id "e2"
                                                        :observed_at "2026-04-01T00:00:00Z"
                                                        :code_ref {:source_id "src-ext"}}}}}
                      {:strict? true})
            bad-graph (graph/validate-graph
                       {:providers custom-providers
                        :sources {"src-mr" {:witness mr-witness}
                                  "src-exp" {:witness {:witness_id "w-exp"
                                                       :kind :experiment
                                                       :experiment_id "e3"
                                                       :observed_at "2026-04-01T00:00:00Z"
                                                       :code_ref {:source_id "src-mr"}}}}}
                       {:strict? true})]
        (is (result/ok? ok-graph) (pr-str (:errors ok-graph)))
        (is (result/err? bad-graph))
        (is (some #(= :graph/invalid-code-ref-target (:code %)) (:errors bad-graph))))
      ;; Drift treats unmounted snapshot-backed gitlab_mr as :unanchored / :no_local_snapshot.
      (let [drift-rep (drift/evaluate-drift
                       [{:source_id "src-mr" :mode :cite}]
                       {:sources {"src-mr" {:witness mr-witness}}
                        :providers custom-providers})]
        (is (= :unanchored (get-in drift-rep [:results 0 :status])))
        (is (= :no_local_snapshot (get-in drift-rep [:results 0 :reason]))))
      ;; Privacy redacts snapshot path on private snapshot-backed gitlab_mr entry.
      (let [redacted (privacy/redact-witness {:witness mr-witness
                                              :path "snapshots/mr-17.json"
                                              :span {:exact "secret MR text"}}
                                             {:providers custom-providers})]
        (is (= (:redacted_path_placeholder (defaults/section :privacy)) (:path redacted)))
        (is (= (:redacted_excerpt_placeholder (defaults/section :privacy)) (get-in redacted [:span :exact])))))))

(deftest layered-stores-precedence-test
  (testing "merges CLI > user > project > witness hints per namespace with deduplication"
    (let [merged (defaults/merge-layered-stores
                  {:cli-stores {"git" ["/cli/mirror.git"]
                                "jj" ["/cli/jj"]}
                   :user-stores {:git ["/user/mirror.git" "/cli/mirror.git"]
                                 :gitlab ["https://gitlab.user.example.org"]}
                   :project-stores {:git ["https://project.example.org/repo.git"]
                                    :web ["https://archive.project.example.org"]}
                   :witness {:kind :vcs_file
                             :vcs "git"
                             :repo "https://witness.example.org/repo.git"
                             :remotes ["https://project.example.org/repo.git"
                                       "https://fork.example.org/repo.git"]}})]
      (is (= ["/cli/mirror.git"
              "/user/mirror.git"
              "https://project.example.org/repo.git"
              "https://witness.example.org/repo.git"
              "https://fork.example.org/repo.git"]
             (get merged "git")))
      (is (= ["/cli/jj"] (get merged "jj")))
      (is (= ["https://gitlab.user.example.org"] (get merged "gitlab")))
      (is (= ["https://archive.project.example.org"] (get merged "web")))))

  (testing "parse-cli-store-spec accepts <ns>=<spec> and fails closed on malformed values"
    (is (= (result/ok ["git" "/mirrors/repo.git"])
           (defaults/parse-cli-store-spec "git=/mirrors/repo.git")))
    (is (= (result/ok ["jj" "/srv/jj"])
           (defaults/parse-cli-store-spec "jj=/srv/jj")))
    (is (result/err? (defaults/parse-cli-store-spec "missing-equals")))
    (is (result/err? (defaults/parse-cli-store-spec "=no-ns")))
    (is (result/err? (defaults/parse-cli-store-spec "git=")))))

(deftest structured-thread-snapshot-normalization-and-projection-test
  (let [raw-gh-v1 (json/generate-string
                   {:state "open"
                    :state_reason nil
                    :labels [{:name "spec"} {:name "bug"}]
                    :draft false
                    :merged_at nil
                    :updated_at "2026-04-01T12:00:00Z"
                    :reactions {:total_count 2 :+1 2}
                    :viewer_can_update true
                    :body "# Proposal\n\nAll snapshots strip volatile metadata.\n"
                    :comments [{:id 1001
                                :user {:login "alice"}
                                :created_at "2026-04-01T12:05:00Z"
                                :updated_at "2026-04-01T12:06:00Z"
                                :reactions {:total_count 1}
                                :body "First review comment."}]})
        raw-gh-churn (json/generate-string
                      {:state "open"
                       :labels [{:name "bug"} {:name "spec"}]
                       :draft false
                       :updated_at "2026-04-05T18:30:00Z"
                       :reactions {:total_count 99 :heart 50}
                       :viewer_can_update false
                       :performed_via_github_app {:id 123}
                       :body "# Proposal\n\nAll snapshots strip volatile metadata.\n"
                       :comments [{:id 1001
                                   :user {:login "alice"}
                                   :created_at "2026-04-01T12:05:00Z"
                                   :updated_at "2026-04-05T18:30:00Z"
                                   :reactions {:total_count 42}
                                   :body "First review comment."}]})
        raw-gitlab (json/generate-string
                    {:state "opened"
                     :labels ["enhancement"]
                     :description "GitLab MR description."
                     :updated_at "2026-04-02T00:00:00Z"
                     :comments [{:id "note_5544"
                                 :author {:username "bob"}
                                 :created_at "2026-04-02T01:00:00Z"
                                 :body "Looks good on GitLab."}]})]
    (testing "normalize-thread-snapshot strips volatile reactions, updated_at, and viewer fields deterministically"
      (let [r1 (provider/normalize-thread-snapshot raw-gh-v1)
            r2 (provider/normalize-thread-snapshot raw-gh-churn)
            r-gl (provider/normalize-thread-snapshot raw-gitlab)]
        (is (result/ok? r1) (pr-str r1))
        (is (result/ok? r2) (pr-str r2))
        (is (= (:text (:value r1)) (:text (:value r2))))
        (is (= {:state "open"
                :labels ["bug" "spec"]
                :draft false
                :body "# Proposal\n\nAll snapshots strip volatile metadata.\n"
                :comments [{:id 1001
                            :author "alice"
                            :created_at "2026-04-01T12:05:00Z"
                            :body "First review comment."}]}
               (:snapshot (:value r1))))
        (is (result/ok? r-gl) (pr-str r-gl))
        (is (= "GitLab MR description." (get-in r-gl [:value :snapshot :body])))
        (is (= "bob" (get-in r-gl [:value :snapshot :comments 0 :author])))))

    (testing "github_issue projects canonical thread JSON for :json_pointer and Markdown for /body anchors"
      (let [issue-witness {:witness_id "w-issue"
                           :kind :discussion
                           :provider "github_issue"
                           :repo "example/repo"
                           :number 42}
            json-entry {:witness issue-witness
                        :container {:kind :json_pointer :pointer "/comments/0/body"}}
            md-entry {:witness issue-witness
                      :container {:kind :paragraph :heading_path ["Proposal"] :index 0}}
            json-proj (provider/project-source json-entry raw-gh-v1)
            md-proj (provider/project-source md-entry raw-gh-v1)]
        (is (result/ok? json-proj))
        (is (= :json (:format (:value json-proj))))
        (let [comment-anchor (anchor/resolve-anchor (:bytes (:value json-proj))
                                                    {:container {:kind :json_pointer :pointer "/comments/0/body"}
                                                     :span {:exact "First review comment." :match_mode :rendered_text}})]
          (is (result/ok? comment-anchor) (pr-str comment-anchor)))
        (is (result/ok? md-proj))
        (is (= :markdown (:format (:value md-proj))))
        (let [body-anchor (anchor/resolve-anchor (:bytes (:value md-proj))
                                                 {:container {:kind :paragraph :heading_path ["Proposal"] :index 0}
                                                  :span {:exact "strip volatile metadata" :match_mode :raw_markdown}})]
          (is (result/ok? body-anchor) (pr-str body-anchor)))))))
