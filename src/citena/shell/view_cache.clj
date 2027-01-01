(ns citena.shell.view-cache
  "Thin effectful shell caching RFC 8785 canonical JSON `:citena/ViewModel`
  projections under `$XDG_CACHE_HOME/citena/views/<input-sha256>.json` with
  atomic temp-file-and-rename writes (`0o700` directory, `0o600` files).

  When `:no-cache true` is passed or `$XDG_CACHE_HOME` points to an unwritable
  or disabled hermetic sandbox environment, cache writes are skipped cleanly
  and the in-memory view model is returned without failing."
  (:require
   [babashka.fs :as bfs]
   [citena.api :as api]
   [citena.defaults :as defaults]
   [citena.hash :as hash]
   [citena.json-parser :as json-parser]
   [citena.kernel.overlay :as overlay]
   [citena.result :as result]
   [citena.schema :as schema]
   [citena.shell.containment :as containment]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files LinkOption Path StandardCopyOption)
   (java.nio.file.attribute FileAttribute PosixFilePermissions)))

(set! *warn-on-reflection* true)

(def ^:private ^"[Ljava.nio.file.CopyOption;" atomic-move-opts
  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))

(def ^:private ^"[Ljava.nio.file.CopyOption;" replace-move-opts
  (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))

(def ^:private ^"[Ljava.nio.file.LinkOption;" nofollow-link-opts
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^:private dir-posix-perms
  (PosixFilePermissions/fromString "rwx------"))

(def ^:private file-posix-perms
  (PosixFilePermissions/fromString "rw-------"))

(defn cache-dir
  "Returns the views cache directory path `$XDG_CACHE_HOME/citena/views`
  (falling back to `$HOME/.cache/citena/views` when `XDG_CACHE_HOME` is unset),
  or `nil` when neither is set."
  ([]
   (cache-dir (System/getenv "XDG_CACHE_HOME") (System/getenv "HOME")))
  ([xdg home]
   (cond
     (and (string? xdg) (not (string/blank? xdg))) (str xdg "/citena/views")
     (and (string? home) (not (string/blank? home))) (str home "/.cache/citena/views")
     :else nil)))

(defn resolve-cache-dir
  "Resolves the effective views cache directory string from `opts`:
  - Explicit `:cache-dir` takes precedence (returning `nil` if explicitly nil/blank).
  - Otherwise checks `:xdg-cache-home` / `:home` overrides or environment vars."
  [opts]
  (cond
    (contains? opts :cache-dir)
    (let [d (:cache-dir opts)]
      (when (and (some? d) (not (string/blank? (str d))))
        (str d)))

    (or (contains? opts :xdg-cache-home) (contains? opts :home))
    (cache-dir (:xdg-cache-home opts) (:home opts))

    :else
    (cache-dir)))

(defn- adapt-source-store
  [store]
  (cond
    (nil? store) nil

    (map? store)
    (fn [{:keys [source-id path]}]
      (when (some? path)
        (get-in store [source-id path])))

    :else store))

(defn- raw-value->sha256
  [raw]
  (cond
    (nil? raw) ":missing"
    (bytes? raw) (hash/sha256-bytes ^bytes raw)
    (string? raw) (hash/sha256-string ^String raw)
    :else (let [res (utf8/->utf8-bytes raw)]
            (if (result/ok? res)
              (hash/sha256-bytes ^bytes (:value res))
              ":invalid"))))

(defn- collect-source-probes
  [loaded-project]
  (let [sources (or (:sources loaded-project) {})
        config (:config loaded-project)
        overlay-opts {:profiles (:profiles loaded-project)
                      :base-profiles (get-in config [:drift :profiles])
                      :max-ignore-span-chars (get-in config [:limits :max_ignore_span_chars])}
        from-sources
        (keep (fn [[sid entry]]
                (let [w (overlay/normalize-source-witness sid (:witness entry))
                      p (or (:path entry) (:path w) (get-in entry [:snapshot :path]))]
                  (when (some? p)
                    {:source-id sid
                     :path p
                     :overlay (medley/assoc-some {:source_id sid :witness w}
                                                 :path p
                                                 :snapshot (:snapshot entry))})))
              (sort-by key sources))
        from-citations
        (keep (fn [cit]
                (let [ov-res (overlay/merge-source-overlay (when (seq sources) sources) cit overlay-opts)]
                  (when (result/ok? ov-res)
                    (let [ov (:value ov-res)]
                      (when (some? (:path ov))
                        {:source-id (:source_id ov)
                         :path (:path ov)
                         :overlay ov})))))
              (:all-citations loaded-project))
        from-code-refs
        (keep (fn [[_ entry]]
                (when-let [cr (get-in entry [:witness :code_ref])]
                  (let [ref-sid (:source_id cr)
                        ref-entry (get sources ref-sid)
                        ref-w (when ref-entry (overlay/normalize-source-witness ref-sid (:witness ref-entry)))
                        ref-p (or (:path cr) (:path ref-entry) (:path ref-w) (get-in ref-entry [:snapshot :path]))]
                    (when (and ref-sid ref-p)
                      {:source-id ref-sid
                       :path ref-p
                       :overlay (medley/assoc-some {:source_id ref-sid :witness ref-w}
                                                   :path ref-p
                                                   :snapshot (:snapshot ref-entry))}))))
              (sort-by key sources))]
    (->> (concat from-sources from-citations from-code-refs)
         (reduce (fn [acc {:keys [source-id path] :as probe}]
                   (let [k [source-id path]]
                     (if (contains? acc k) acc (assoc acc k probe))))
                 (sorted-map))
         vals)))

(defn- compute-source-digests
  [loaded-project source-store]
  (let [store-fn (adapt-source-store source-store)]
    (if (nil? store-fn)
      {}
      (into (sorted-map)
            (map (fn [{:keys [source-id path overlay]}]
                   (let [raw (store-fn {:source-id source-id :path path :overlay overlay})
                         k (str source-id "\u0000" path)]
                     [k (raw-value->sha256 raw)])))
            (collect-source-probes loaded-project)))))

(defn compute-cache-key
  "Computes the deterministic SHA-256 input cache key over `citena` version,
  canonical loaded project graph/IR/config/ledger digest, resolved source file
  digests, optional `effective-enforcement` digest, `show_private`, and
  evaluation flags.

  Returns `{:digest \"sha256:<64 hex>\" :hex \"<64 hex>\" :inputs {...}}`."
  ([loaded-project]
   (compute-cache-key loaded-project {}))
  ([loaded-project opts]
   (let [config (:config loaded-project)
         show-private? (true? (if (contains? opts :show-private)
                                (:show-private opts)
                                (get-in config [:privacy :show_private] false)))
         strict? (boolean (if (contains? opts :strict?)
                            (:strict? opts)
                            (get-in config [:drift :strict] true)))
         skip-drift? (boolean (or (:skip-drift? opts) (:graph-only? opts)))
         check-mode (cond
                      (true? (:full-audit opts)) "full"
                      (some? (:check-mode opts)) (name (:check-mode opts))
                      :else (name (or (get-in config [:drift :check_mode]) :layered)))
         citena-ver (or (:citena-version opts) (defaults/citena-version))
         project-snapshot {:config (select-keys config [:drift :privacy :limits])
                           :sources_catalog (:sources-catalog loaded-project)
                           :works (:works loaded-project)
                           :sources (:sources loaded-project)
                           :witnesses (:witnesses loaded-project)
                           :profiles (:profiles loaded-project)
                           :citations_manifest (:citations-manifest loaded-project)
                           :ir (:ir loaded-project)
                           :ledgers (:ledgers loaded-project)
                           :graph_nodes (get-in loaded-project [:graph :nodes])}
         project-digest (hash/sha256-canonical-json project-snapshot)
         source-digests (compute-source-digests loaded-project (:source-store opts))
         enforcement (:enforcement opts)
         enforcement-digest (when (some? enforcement)
                              (hash/sha256-canonical-json enforcement))
         inputs (medley/assoc-some
                 {:schema_version 1
                  :citena_version citena-ver
                  :project_digest project-digest
                  :source_digests source-digests
                  :show_private show-private?
                  :strict strict?
                  :skip_drift skip-drift?
                  :check_mode check-mode
                  :no_suppress (boolean (:no-suppress? opts))
                  :include_agent_reasons (boolean (:include-agent-reasons? opts))}
                 :enforcement_digest enforcement-digest
                 :as_of (:as-of opts)
                 :target_release (:target-release opts)
                 :target_hashes (:target-hashes opts)
                 :excerpts (:excerpts opts))
         digest (hash/sha256-canonical-json inputs)
         hex (subs digest (count "sha256:"))]
     {:digest digest
      :hex hex
      :inputs inputs})))

(defn- set-posix-perms-best-effort!
  [^Path path perms]
  (try
    (Files/setPosixFilePermissions path perms)
    (catch UnsupportedOperationException _ nil)))

(defn- create-private-temp-file!
  [^Path dir]
  (try
    (let [attr (PosixFilePermissions/asFileAttribute file-posix-perms)
          attrs (into-array FileAttribute [attr])]
      (Files/createTempFile dir ".citena-view-" ".tmp" attrs))
    (catch UnsupportedOperationException _
      (Files/createTempFile dir ".citena-view-" ".tmp" (make-array FileAttribute 0)))))

(defn- try-read-cached-view-model
  [^Path cache-file max-bytes]
  (try
    (when (and (Files/exists cache-file nofollow-link-opts)
               (Files/isRegularFile cache-file nofollow-link-opts)
               (not (Files/isSymbolicLink cache-file)))
      (let [bytes-res (containment/read-bounded-bytes
                       cache-file max-bytes :cache/file-too-large
                       #(str "Cached view model exceeds max_file_bytes (" % ")"))]
        (when (result/ok? bytes-res)
          (let [utf8-res (utf8/decode-strict (:value bytes-res) {})]
            (when (result/ok? utf8-res)
              (let [raw-json (:value utf8-res)
                    parsed (json-parser/parse-json-strict raw-json)]
                (when (result/ok? parsed)
                  (let [decoded (schema/decode :citena/ViewModel (:value parsed))
                        valid-res (schema/validate :citena/ViewModel decoded)]
                    (when (result/ok? valid-res)
                      {:view-model (:value valid-res)
                       :json raw-json})))))))))
    (catch Exception _ nil)))

(defn- try-write-cached-view-model!
  [^Path dir ^Path target ^String canonical-json]
  (try
    (when (and (Files/exists dir nofollow-link-opts)
               (or (Files/isSymbolicLink dir) (not (Files/isDirectory dir nofollow-link-opts))))
      (throw (IOException. (str "Cache directory path is not a regular directory: " dir))))
    (when (and (Files/exists target nofollow-link-opts)
               (Files/isSymbolicLink target))
      (throw (IOException. (str "Refusing to overwrite symlink in view cache: " target))))
    (Files/createDirectories dir (make-array FileAttribute 0))
    (set-posix-perms-best-effort! dir dir-posix-perms)
    (let [^Path tmp (create-private-temp-file! dir)
          ^bytes bs (.getBytes canonical-json StandardCharsets/UTF_8)]
      (try
        (Files/write tmp bs containment/empty-open-opts)
        (set-posix-perms-best-effort! tmp file-posix-perms)
        (try
          (Files/move tmp target atomic-move-opts)
          (catch AtomicMoveNotSupportedException _
            (Files/move tmp target replace-move-opts)))
        true
        (finally
          (try
            (Files/deleteIfExists tmp)
            (catch IOException _ nil)))))
    (catch IOException _ false)
    (catch SecurityException _ false)
    (catch UnsupportedOperationException _ false)))

(defn resolve-view-model!
  "Loads or derives a validated `:citena/ViewModel` and its RFC 8785 canonical
  JSON string, using the content-hash cache at
  `$XDG_CACHE_HOME/citena/views/<input-sha256>.json`.

  Options:
  - `:no-cache` — skip both cache reads and writes (zero filesystem touches).
  - `:cache-dir` — explicit views cache directory override.
  - `:xdg-cache-home` / `:home` — explicit XDG/HOME overrides (for tests).
  - `:citena-version` — explicit version override included in the cache key.
  - All `citena.api/view-model` options (`:source-store`, `:enforcement`,
    `:show-private`, `:strict?`, `:skip-drift?`, etc.).

  Returns a `citena.result` holding:
  `{:view-model map :json canonical-json-str :cache-key hex :cache-digest sha256 :cache-path path-or-nil :cache-status :hit|:miss|:bypassed|:skipped}`."
  ([project]
   (resolve-view-model! project {}))
  ([project opts]
   (let [no-cache? (true? (:no-cache opts))
         api-load-opts (select-keys opts [:defaults :raw-files :frontend :frontends
                                          :leaf-handlers :extension-keys :known-refs
                                          :ledger-detail-schemas :parsers :registry
                                          :strict? :as-of :providers :user-providers])
         strict-escalation? (and (map? project)
                                 (true? (:citena.api/loaded? project))
                                 (true? (:strict? opts))
                                 (not (true? (:citena.api/strict? project))))
         load-res (if (and (map? project)
                           (true? (:citena.api/loaded? project))
                           (not strict-escalation?)
                           (empty? (dissoc api-load-opts :strict?)))
                    (result/ok project)
                    (api/load-project project api-load-opts))]
     (result/bind
      load-res
      (fn [loaded-proj]
        (let [{:keys [digest hex]} (compute-cache-key loaded-proj opts)
              resolved-dir (when-not no-cache? (resolve-cache-dir opts))
              ^Path dir-path (when resolved-dir (bfs/path resolved-dir))
              ^Path target-path (when dir-path (bfs/path dir-path (str hex ".json")))
              max-bytes (long (or (get-in loaded-proj [:config :limits :max_file_bytes])
                                  (:max_file_bytes (defaults/section :limits))
                                  16777216))
              cached (when (and (not no-cache?) (some? target-path))
                       (try-read-cached-view-model target-path max-bytes))]
          (if cached
            (result/ok {:view-model (:view-model cached)
                        :json (:json cached)
                        :cache-key hex
                        :cache-digest digest
                        :cache-path (str target-path)
                        :cache-status :hit})
            (result/map-ok
             (api/view-model loaded-proj opts)
             (fn [vm]
               (let [canonical-json (hash/canonical-json vm)]
                 (cond
                   no-cache?
                   {:view-model vm
                    :json canonical-json
                    :cache-key hex
                    :cache-digest digest
                    :cache-path nil
                    :cache-status :bypassed}

                   (nil? target-path)
                   {:view-model vm
                    :json canonical-json
                    :cache-key hex
                    :cache-digest digest
                    :cache-path nil
                    :cache-status :skipped}

                   (try-write-cached-view-model! dir-path target-path canonical-json)
                   {:view-model vm
                    :json canonical-json
                    :cache-key hex
                    :cache-digest digest
                    :cache-path (str target-path)
                    :cache-status :miss}

                   :else
                   {:view-model vm
                    :json canonical-json
                    :cache-key hex
                    :cache-digest digest
                    :cache-path nil
                    :cache-status :skipped})))))))))))
