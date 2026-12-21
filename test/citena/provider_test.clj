(ns citena.provider-test
  (:require
   [cheshire.core :as json]
   [citena.anchor :as anchor]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.drift :as drift]
   [citena.graph :as graph]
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
        git-blob-entry {:witness {:witness_id "w-blob"
                                  :kind :git_blob
                                  :repo "example/repo"
                                  :rev "0123456789abcdef"
                                  :path "docs/proposal.md"
                                  :presentation_url "https://github.com/example/repo/blob/0123456789abcdef/docs/proposal.md"}}
        issue-entry {:witness {:witness_id "w-issue"
                               :kind :github_issue
                               :repo "example/repo"
                               :number 42
                               :presentation_url "https://github.com/example/repo/issues/42"}}
        comment-entry {:witness {:witness_id "w-comment"
                                 :kind :github_pr_comment
                                 :repo "example/repo"
                                 :number 99
                                 :comment_id 1001}}
        ci-run-entry {:witness {:witness_id "w-ci"
                                :kind :ci_run
                                :repo "example/repo"
                                :run_id 500}}]
    (testing "github_issue, github_pr_comment, and git_blob project to identical 3-level Markdown envelopes without scraping presentation_url"
      (let [blob-proj (provider/project-source git-blob-entry md-body)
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
                     {:providers {:gitlab_issue {:witness_kind :github_issue
                                                 :format :json
                                                 :projection {:kind :json_pointer
                                                              :pointer "/description"
                                                              :inner_format :markdown}
                                                 :presentation_url_template "https://gitlab.example.com/{repo}/-/issues/{number}"}}})
            gl-entry {:witness {:witness_id "w-gl"
                                :kind :github_issue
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
                                                             :kind :github_issue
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
        (is (true? (:passed? (:value ok-res))))
        (is (= :fresh (get-in ok-res [:value :drift :results 0 :status])))
        (is (result/ok? drift-res))
        (is (= :quote-drift (get-in drift-res [:value :results 0 :status])))
        (is (true? (get-in drift-res [:value :results 0 :redacted])))
        (is (not (string/includes? (pr-str (:value drift-res)) "internal.example.com")))
        (is (not (string/includes? (pr-str (:value drift-res)) "Secret invariant CHANGED")))))))

(deftest graph-code-ref-referential-integrity-test
  (let [git-blob-src {:witness {:witness_id "w-probe"
                                :kind :git_blob
                                :repo "https://example.org/r.git"
                                :rev "0123456789abcdef"
                                :path "scripts/probe.clj"}}
        web-src {:witness {:witness_id "w-web"
                           :kind :web_doc
                           :url "https://example.org/doc"}}]
    (testing "accepts code_ref pointing to git_blob or git_span"
      (let [res (graph/validate-graph
                 {:sources {"src-probe" git-blob-src
                            "src-exp" {:witness {:witness_id "w-exp"
                                                 :kind :code_experiment
                                                 :experiment_id "exp-1"
                                                 :observed_at "2026-04-01T00:00:00Z"
                                                 :code_ref {:source_id "src-probe"
                                                            :rev "0123456789abcdef"}}}}}
                 {:strict? true})]
        (is (result/ok? res))))

    (testing "rejects dangling code_ref source_id"
      (let [res (graph/validate-graph
                 {:sources {"src-exp" {:witness {:witness_id "w-exp"
                                                 :kind :code_experiment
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
                                                 :kind :code_experiment
                                                 :experiment_id "exp-1"
                                                 :observed_at "2026-04-01T00:00:00Z"
                                                 :code_ref {:source_id "src-web"}}}}}
                 {:strict? true})]
        (is (result/err? res))
        (is (some #(= :graph/invalid-code-ref-target (:code %)) (:errors res)))))

    (testing "drift/classification-table remains strictly 16 entries and unchanged"
      (is (= 16 (count drift/classification-table)))
      (is (= :fresh (:status (drift/classify-hashes true true true true))))
      (is (= :ambient-update (:status (drift/classify-hashes false true true true))))
      (is (= :context-drift (:status (drift/classify-hashes true false true true))))
      (is (= :quote-drift (:status (drift/classify-hashes true true true false))))
      (is (not= sha-a sha-b)))))
