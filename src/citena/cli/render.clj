(ns citena.cli.render
  "CLI handlers and option specifications for `citena render` and `citena serve`."
  (:require
   [citena.cli.common :as cli-common]
   [citena.cli.format :as cli-fmt]
   [citena.emit.citations-md :as emit-citations]
   [citena.emit.html :as emit-html]
   [citena.result :as result]
   [citena.shell.http-server :as http-server]
   [citena.shell.view-cache :as view-cache]
   [clojure.string :as string]
   [medley.core :as medley]))

(def ^:private view-project-spec
  (merge (dissoc cli-common/common-spec :format)
         cli-common/ledger-eval-spec
         {:strict {:coerce :boolean
                   :desc "Escalate context_drift and watch gaps when computing drift badges (default from defaults.yaml; pass --no-strict to disable)"}
          :graph-only {:coerce :boolean
                       :desc "Skip source drift evaluation when deriving view-model.json"}
          :full-audit {:coerce :boolean
                       :desc "Disable layered short-circuiting and recompute all Level 1-3 hashes"}
          :no-suppress {:coerce :boolean
                        :desc "Disable outer_churn: suppress globally when evaluating drift"}
          :enforcement {:ref "<file>"
                        :coerce :string
                        :desc "Optional norma v1.0 effective-enforcement.yaml or JSON file"}
          :no-cache {:coerce :boolean
                     :desc "Bypass $XDG_CACHE_HOME/citena/views/<sha256>.json cache"}
          :title {:ref "<text>"
                  :coerce :string
                  :desc "Override title for rendered Markdown or HTML viewer"}}))

(def render-spec
  (merge view-project-spec
         {:format (cli-common/format-option-spec #{"json" "md" "html"} "json" "<json|md|html>")
          :out {:ref "<path>"
                :coerce :string
                :desc "Write rendered file (json, md, or html --single-file) or directory (html)"}
          :single-file {:coerce :boolean
                        :desc "Emit a self-contained single HTML document (--format html only)"}
          :check {:coerce :boolean
                  :desc "Fail with exit 1 when --out differs from rendered output without writing"}}))

(def serve-spec
  (merge view-project-spec
         {:bind {:ref "<addr>"
                 :coerce :string
                 :default http-server/default-bind
                 :desc "Bind address (default 127.0.0.1; non-loopback requires --allow-non-loopback)"}
          :port {:ref "<port>"
                 :coerce :long
                 :default http-server/default-port
                 :desc "TCP port to listen on (0 for an ephemeral OS-assigned port)"}
          :allow-non-loopback {:coerce :boolean
                               :desc "Explicitly permit binding non-loopback network interfaces"}
          :format (cli-common/format-option-spec #{"human" "json"} "human" "<human|json>")}))

(defn render-error-response
  "Formats `render` errors as JSON only when `--format json` was requested;
  otherwise writes human diagnostics to stderr."
  [fmt errors]
  (cli-common/error-response (if (= "json" fmt) "json" "human") errors))

(defn- load-optional-enforcement
  [opts]
  (let [path (:enforcement opts)]
    (cond
      (nil? path)
      (result/ok nil)

      (string/blank? path)
      (result/err :cli/invalid-enforcement "--enforcement path must not be blank")

      :else
      (result/bind
       (cli-common/read-yaml-or-json-file path)
       (fn [parsed]
         (if (map? parsed)
           (result/ok parsed)
           (result/err :cli/invalid-enforcement
                       (str "Enforcement file must contain a YAML or JSON mapping: " path)
                       [path])))))))

(defn- resolve-project-view-model!
  [working-dir opts]
  (result/let-ok [{:keys [project raw-project source-store source-inventory]}
                  (cli-common/load-project-for-cli working-dir opts true)
                  normalizers (cli-common/resolve-cli-normalizers opts)
                  enforcement (load-optional-enforcement opts)
                  :let [show-private? (cli-common/resolve-cli-show-private opts raw-project)]
                  vm-res (view-cache/resolve-view-model!
                          project
                          (-> {:source-store source-store
                               :source-inventory source-inventory
                               :normalizers normalizers
                               :strict? (cli-common/resolve-cli-strict opts raw-project)
                               :skip-drift? (boolean (:graph-only opts))
                               :no-suppress? (boolean (:no-suppress opts))
                               :no-cache (boolean (:no-cache opts))}
                              (cli-common/assoc-cli-show-private opts)
                              (medley/assoc-some
                               :enforcement enforcement
                               :full-audit (when (:full-audit opts) true)
                               :as-of (:as-of opts)
                               :target-release (:target-release opts))))]
    (result/ok (assoc vm-res :show-private? show-private?))))

(defn- human-render-write
  [wr]
  (str "render: wrote " (count (:written wr))
       ", unchanged " (count (:unchanged wr))
       " under " (or (:out wr) (:out-dir wr)) "\n"))

(defn- emit-single-file-response
  [opts fmt content]
  (if-let [out-path (:out opts)]
    (cli-common/result->cli-response
     fmt
     (cli-common/split-output-file-target out-path)
     (fn [{:keys [parent-dir filename]}]
       (cli-common/check-or-write-outputs
        opts "human" parent-dir {filename content}
        {:check-ok "render --check: OK\n"
         :check-fail "render --check: OUT OF DATE\n"
         :write-human-fn (fn [_] (str "render: wrote " out-path "\n"))}))
     render-error-response)
    {:exit cli-common/exit-ok
     :out content
     :err ""}))

(defn- validate-render-flags
  [opts fmt]
  (cond
    (and (:single-file opts) (not= "html" fmt))
    (result/err :cli/conflicting-flags "--single-file is only supported with --format html")

    (and (:check opts) (string/blank? (:out opts)))
    (result/err :cli/missing-out "render --check requires --out <path>")

    (and (= "html" fmt) (not (:single-file opts)) (string/blank? (:out opts)))
    (result/err :cli/missing-out "render --format html without --single-file requires --out <dir>")

    :else
    (result/ok nil)))

(defn handle-render
  "Executes `citena render --format <json|md|html>` returning a CLI response map."
  [working-dir opts fmt]
  (let [flag-res (validate-render-flags opts fmt)]
    (if (result/err? flag-res)
      (render-error-response fmt (:errors flag-res))
      (cli-common/result->cli-response
       fmt
       (result/let-ok [{:keys [view-model json show-private?]}
                       (resolve-project-view-model! working-dir opts)]
         (case fmt
           "json"
           (result/ok {:kind :single-file
                       :content (str json "\n")})

           "md"
           (result/map-ok
            (emit-citations/render-result
             view-model
             (medley/assoc-some {:show-private show-private?}
                                :title (:title opts)))
            (fn [md] {:kind :single-file :content md}))

           "html"
           (if (:single-file opts)
             (result/map-ok
              (emit-html/render-single-file
               view-model
               (medley/assoc-some {:view-model-json json}
                                  :title (:title opts)))
              (fn [html] {:kind :single-file :content html}))
             (result/map-ok
              (emit-html/render-directory
               view-model
               (medley/assoc-some {:view-model-json json}
                                  :title (:title opts)))
              (fn [files] {:kind :directory :files files})))))
       (fn [{:keys [kind content files]}]
         (if (= :directory kind)
           (cli-common/check-or-write-outputs
            opts "human" (:out opts) files
            {:check-ok "render --check: OK\n"
             :check-fail "render --check: OUT OF DATE\n"
             :write-human-fn human-render-write})
           (emit-single-file-response opts fmt content)))
       render-error-response))))

(defn- print-serve-ready!
  [fmt {:keys [host port url]}]
  (let [line (if (= "json" fmt)
               (cli-fmt/format-json {:bind host :port port :url url})
               (str "Serving Citena viewer at " url "\n"))]
    (print line)
    (flush)))

(defn handle-serve
  "Executes `citena serve` starting a GraalVM-safe loopback read-only HTTP
  server backed by JDK 25 `com.sun.net.httpserver.HttpServer`."
  ([working-dir opts fmt]
   (handle-serve working-dir opts fmt http-server/serve-blocking!))
  ([working-dir opts fmt serve-fn]
   (let [bind-host (if (contains? opts :bind) (:bind opts) http-server/default-bind)
         port (if (contains? opts :port) (:port opts) http-server/default-port)
         allow-non-loopback? (true? (:allow-non-loopback opts))]
     (cli-common/result->cli-response
      fmt
      (result/let-ok [_ (http-server/validate-bind-address bind-host allow-non-loopback?)
                      _ (http-server/validate-port port)
                      {:keys [view-model json]} (resolve-project-view-model! working-dir opts)
                      files (emit-html/render-directory
                             view-model
                             (medley/assoc-some {:view-model-json json}
                                                :title (:title opts)))]
        (serve-fn files {:bind bind-host
                         :port port
                         :allow-non-loopback allow-non-loopback?
                         :on-ready #(print-serve-ready! fmt %)}))
      (fn [_]
        {:exit cli-common/exit-ok :out "" :err ""})))))
