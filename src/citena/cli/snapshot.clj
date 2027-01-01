(ns citena.cli.snapshot
  "CLI handlers for `citena snapshot {check,capture,fetch,refresh}` and `citena route`."
  (:require
   [babashka.fs :as bfs]
   [citena.api :as api]
   [citena.cli.common :as cli-common]
   [citena.cli.format :as cli-fmt]
   [citena.defaults :as defaults]
   [citena.result :as result]
   [citena.shell.capture-cmd :as capture-cmd]
   [citena.shell.fs :as fs]
   [citena.shell.sources :as sources]
   [citena.yaml :as yaml]
   [clojure.string :as string]
   [medley.core :as medley]))

(defn snapshot-error-response
  [fmt errors]
  (merge {:exit cli-common/exit-usage-or-io}
         (cli-fmt/format-error-output fmt errors)))

(defn run-capture-for-cli
  [working-dir opts]
  (let [url (:url opts)]
    (if (or (nil? url) (string/blank? url))
      (result/err :cli/missing-url "snapshot capture requires a <url> argument" [:url])
      (result/let-ok [proj-defaults (cli-common/read-project-defaults-for-cli working-dir opts)
                      {:keys [user-routes user-providers user-stores user-config-path]}
                      (cli-common/read-user-routes-and-providers-for-cli opts)
                      cli-cap-pairs (result/collect
                                     (map capture-cmd/parse-cli-capture-cmd-spec
                                          (or (:capture-cmd opts) [])))
                      cli-stores (cli-common/parse-cli-stores opts)]
        (capture-cmd/capture-url!
         url
         (:out opts)
         (medley/assoc-some {:capture-cmds (into {} cli-cap-pairs)
                             :env-allowlist (vec (or (:env-allow opts) []))
                             :show-private (boolean (:show-private opts))}
                            :source-id (:source-id opts)
                            :project-defaults proj-defaults
                            :user-routes user-routes
                            :user-providers user-providers
                            :user-stores user-stores
                            :cli-stores (when (seq cli-stores) cli-stores)
                            :fetch-cache-path (:fetch-cache opts)
                            :user-config-path user-config-path))))))

(defn handle-snapshot-capture
  [working-dir opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [cap (run-capture-for-cli working-dir opts)]
     (let [public-cap (dissoc cap :bytes)]
       (cond
         (= "json" fmt)
         (result/ok (cli-fmt/format-json public-cap))

         (true? (:not_modified public-cap))
         (if (= "human" fmt)
           (result/ok (cli-fmt/human-capture-result public-cap nil))
           (yaml/emit-string public-cap))

         :else
         (result/map-ok (yaml/emit-string (:source_entry public-cap))
                        #(if (= "human" fmt) (cli-fmt/human-capture-result public-cap %) %)))))
   (fn [out-str]
     {:exit cli-common/exit-ok :out out-str :err ""})))

(defn- resolve-snapshots-root-dir
  [project-dir raw-project]
  (let [snaps-sub (or (get-in raw-project [:defaults :project :snapshots_dir])
                      (get-in raw-project [:defaults "project" "snapshots_dir"])
                      (:snapshots_dir (defaults/section :project))
                      "snapshots")]
    (result/map-ok
     (sources/validate-relative-path snaps-sub)
     #(str (bfs/path project-dir %)))))

(defn handle-snapshot-check
  [working-dir opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [rel-path (if (some? (:path opts))
                              (sources/validate-relative-path (:path opts))
                              (result/ok nil))
                   {:keys [project source-store]} (cli-common/load-project-for-cli working-dir opts false)
                   normalizers (cli-common/resolve-cli-normalizers opts)
                   cand-bytes (sources/read-candidate-bytes
                               (:candidate opts)
                               {:allowed-store-roots (:allow-store-root opts)
                                :max-file-bytes (get-in project [:config :limits :max_file_bytes])})]
     (api/check-snapshot
      project
      cand-bytes
      (-> {:source-id (:source-id opts)
           :kernel-only? (boolean (:kernel-only opts))
           :source-store source-store
           :normalizers normalizers}
          (cli-common/assoc-cli-show-private opts)
          (medley/assoc-some :path rel-path))))
   (fn [report]
     {:exit (if (:should_update report) cli-common/exit-check-failed cli-common/exit-ok)
      :out (cli-fmt/render-formatted fmt report #(cli-fmt/human-snapshot-check report))
      :err ""})
   snapshot-error-response))

(defn handle-snapshot-fetch
  [working-dir opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [{:keys [project raw-project project-dir]} (cli-common/load-project-for-cli working-dir opts false)
                   :let [sid (:source-id opts)
                         source-entry (get (:sources project) sid)]
                   _ (if (some? source-entry)
                       (result/ok nil)
                       (result/err :snapshot/unknown-source
                                   (str "Unknown source_id: " sid)
                                   [:source_id]))
                   snaps-root (resolve-snapshots-root-dir project-dir raw-project)
                   {:keys [user-routes user-providers user-stores user-config-path]}
                   (cli-common/read-user-routes-and-providers-for-cli opts)
                   cli-cap-pairs (result/collect
                                  (map capture-cmd/parse-cli-capture-cmd-spec
                                       (or (:capture-cmd opts) [])))
                   cli-stores (cli-common/parse-cli-stores opts)]
     (capture-cmd/fetch-source!
      sid
      source-entry
      snaps-root
      (medley/assoc-some {:capture-cmds (into {} cli-cap-pairs)
                          :env-allowlist (vec (or (:env-allow opts) []))
                          :show-private (boolean (:show-private opts))}
                         :project-defaults (:defaults raw-project)
                         :user-routes user-routes
                         :user-providers user-providers
                         :user-stores user-stores
                         :cli-stores (when (seq cli-stores) cli-stores)
                         :fetch-cache-path (:fetch-cache opts)
                         :user-config-path user-config-path)))
   (fn [res]
     {:exit cli-common/exit-ok
      :out (cli-fmt/render-formatted fmt res #(cli-fmt/human-snapshot-fetch res))
      :err ""})
   snapshot-error-response))

(defn handle-snapshot-refresh
  [working-dir opts fmt]
  (cli-common/result->cli-response
   fmt
   (result/let-ok [{:keys [project raw-project project-dir source-store]}
                   (cli-common/load-project-for-cli working-dir opts false)
                   normalizers (cli-common/resolve-cli-normalizers opts)
                   snaps-root (resolve-snapshots-root-dir project-dir raw-project)
                   {:keys [user-routes user-providers user-stores user-config-path]}
                   (cli-common/read-user-routes-and-providers-for-cli opts)
                   cli-cap-pairs (result/collect
                                  (map capture-cmd/parse-cli-capture-cmd-spec
                                       (or (:capture-cmd opts) [])))
                   cli-stores (cli-common/parse-cli-stores opts)
                   :let [sources-map (:sources project)
                         requested-sid (:source-id opts)
                         target-ids (if (some? requested-sid)
                                      [requested-sid]
                                      (->> sources-map
                                           (keep (fn [[sid entry]] (when (:snapshot entry) sid)))
                                           sort
                                           vec))]
                   _ (if (and (some? requested-sid) (not (contains? sources-map requested-sid)))
                       (result/err :snapshot/unknown-source
                                   (str "Unknown source_id: " requested-sid)
                                   [:source_id])
                       (result/ok nil))]
     (let [cap-opts (medley/assoc-some {:capture-cmds (into {} cli-cap-pairs)
                                        :env-allowlist (vec (or (:env-allow opts) []))
                                        :show-private (boolean (:show-private opts))}
                                       :project-defaults (:defaults raw-project)
                                       :user-routes user-routes
                                       :user-providers user-providers
                                       :user-stores user-stores
                                       :cli-stores (when (seq cli-stores) cli-stores)
                                       :fetch-cache-path (:fetch-cache opts)
                                       :user-config-path user-config-path)
           force? (boolean (:force opts))
           kernel-only? (boolean (:kernel-only opts))]
       (result/map-ok
        (result/collect
         (map (fn [sid]
                (let [entry (get sources-map sid)]
                  (result/let-ok [acq (capture-cmd/acquire-source-bytes sid entry cap-opts)]
                    (if (true? (:not_modified acq))
                      (result/ok (medley/assoc-some
                                  {:source_id sid
                                   :provider (:provider acq)
                                   :mode (:mode acq)
                                   :verdict :identical
                                   :should_update false
                                   :action :not_modified
                                   :not_modified true
                                   :changed false}
                                  :path (:path acq)
                                  :sha256 (:sha256 acq)
                                  :previous_sha256 (:previous_sha256 acq)
                                  :upstream_sha256 (when (= :excerpt (:mode acq))
                                                     (:upstream_sha256 acq))))
                      (result/let-ok [chk (api/check-snapshot
                                           project
                                           (:upstream_bytes acq)
                                           (-> {:source-id sid
                                                :kernel-only? kernel-only?
                                                :source-store source-store
                                                :normalizers normalizers}
                                               (cli-common/assoc-cli-show-private opts)
                                               (medley/assoc-some :ancestry-status (:ancestry_status acq)
                                                                  :previous-rev (:previous_rev acq)
                                                                  :observed-rev (:observed_rev acq))))
                                      :let [verdict (:verdict chk)
                                            should-write? (or force? (= :kernel_changed verdict))]
                                      action (if should-write?
                                               (result/map-ok
                                                (fs/write-bytes-atomically! snaps-root {(:path acq) (:bytes acq)})
                                                #(if (seq (:written %)) :written :unchanged))
                                               (result/ok :skipped))]
                        (result/ok (medley/assoc-some
                                    {:source_id sid
                                     :provider (:provider acq)
                                     :path (:path acq)
                                     :mode (:mode acq)
                                     :verdict verdict
                                     :should_update (:should_update chk)
                                     :action action
                                     :sha256 (:sha256 acq)
                                     :changed (not= (:sha256 acq) (:previous_sha256 acq))}
                                    :previous_sha256 (:previous_sha256 acq)
                                    :upstream_sha256 (when (= :excerpt (:mode acq))
                                                       (:upstream_sha256 acq))
                                    :ancestry_status (:ancestry_status chk)
                                    :previous_rev (:previous_rev chk)
                                    :observed_rev (:observed_rev chk))))))))
              target-ids))
        (fn [items]
          (let [counts (frequencies (map :action items))
                not-mod (get counts :not_modified 0)]
            {:schema_version 1
             :snapshots_dir snaps-root
             :summary (cond-> {:total (count items)
                               :written (get counts :written 0)
                               :unchanged (get counts :unchanged 0)
                               :skipped (get counts :skipped 0)}
                        (pos? not-mod) (assoc :not_modified not-mod))
             :results (vec items)})))))
   (fn [report]
     {:exit cli-common/exit-ok
      :out (cli-fmt/render-formatted fmt report #(cli-fmt/human-snapshot-refresh report))
      :err ""})
   snapshot-error-response))

(defn handle-route
  [working-dir opts fmt]
  (let [url (:url opts)]
    (if (or (nil? url) (string/blank? url))
      (cli-common/error-response fmt [(result/error :cli/missing-url "route requires a <url> argument" [:url])])
      (cli-common/result->cli-response
       fmt
       (result/let-ok [user-routes (cli-common/read-user-routes-for-cli opts)
                       project-routes (cli-common/read-project-routes-for-cli working-dir opts)]
         (api/route-url url
                        (medley/assoc-some
                         {:show-private (boolean (:show-private opts))}
                         :user-routes user-routes
                         :project-routes project-routes)))
       (fn [matched]
         {:exit cli-common/exit-ok
          :out (cli-fmt/render-formatted fmt matched #(cli-fmt/human-route matched))
          :err ""})))))
