(ns citena.emit.rationale
  "Pure `rationale.md` emitter documenting included maintainer rationale,
  `omitted`/`rejected`/`superseded` items (including `:node-classifier`
  omission reasons), `rejected_alternatives`, and `diverge` notes with
  universal `citena.privacy` redaction."
  (:require
   [citena.defaults :as defaults]
   [citena.privacy :as privacy]
   [clojure.string :as string]))

(defn- scrub-private-paths
  [^String text paths placeholder]
  (if (or (empty? paths) (string/blank? text))
    text
    (reduce (fn [s p]
              (string/replace s p placeholder))
            text
            paths)))

(defn- attach-source-witness
  [citation sources]
  (if (and (map? citation) (nil? (:witness citation)))
    (if-let [w (get-in sources [(:source_id citation) :witness])]
      (assoc citation :witness w)
      citation)
    citation))

(defn- redact-record
  [record sources redact-opts]
  (let [with-witnesses (cond-> record
                         (vector? (:citations record))
                         (update :citations #(mapv (fn [c] (attach-source-witness c sources)) %)))]
    (privacy/redact-provenance with-witnesses redact-opts)))

(defn- witness-label
  [wid witnesses sources placeholder show-private?]
  (let [w (or (get witnesses wid)
              (some (fn [[_ entry]]
                      (when (= wid (get-in entry [:witness :witness_id]))
                        (:witness entry)))
                    sources))]
    (if (and (not show-private?) (privacy/private-witness? w))
      (str wid " (" placeholder ")")
      wid)))

(defn- format-reason-bullets
  [reasons]
  (map (fn [{:keys [audience text]}]
         (str "  - **" (name (or audience :maintainer)) ":** " (string/trim (str text))))
       reasons))

(defn- render-disposition-section
  [heading records]
  (when (seq records)
    (let [entries (map (fn [rec]
                         (let [header (str "- **`" (:id rec) "`**"
                                           (when (not= (:declared_disposition rec) (:disposition rec))
                                             (str " (declared `" (name (:declared_disposition rec)) "`)"))
                                           ":")
                               cls-line (when-let [cr (:classifier_reason rec)]
                                          [(str "  - **classifier:** " (string/trim (:text cr)))])
                               cls-text (get-in rec [:classifier_reason :text])
                               other-maint (filter #(not= (:text %) cls-text)
                                                   (:maintainer_reasons rec))
                               maint-lines (format-reason-bullets other-maint)
                               cit-lines (for [cr (:citation_reasons rec)
                                               r (:maintainer_reasons cr)]
                                           (str "  - **citation `"
                                                (or (:source_id cr) (str "#" (:citation_index cr)))
                                                "`:** " (string/trim (:text r))))
                               body-lines (concat cls-line maint-lines cit-lines)]
                           (if (seq body-lines)
                             (string/join "\n" (cons header body-lines))
                             (str "- **`" (:id rec) "`**"))))
                       (sort-by :id records))]
      (str "## " heading "\n\n" (string/join "\n" entries)))))

(defn- render-included-rationale
  [records]
  (let [with-maint (->> records
                        (filter (fn [r]
                                  (and (:included? r)
                                       (or (seq (:maintainer_reasons r))
                                           (some #(seq (:maintainer_reasons %))
                                                 (:citation_reasons r))))))
                        (sort-by :id))]
    (render-disposition-section "Included maintainer rationale" with-maint)))

(defn- render-rejected-alternatives
  [records witnesses sources placeholder show-private?]
  (let [alts (->> records
                  (mapcat (fn [rec]
                            (map #(assoc % :node_id (:id rec))
                                 (:rejected_alternatives rec))))
                  (sort-by (juxt #(or (:node_id %) "") #(or (:option %) ""))))]
    (when (seq alts)
      (let [entries (map (fn [alt]
                           (let [header (str "- **`" (:node_id alt) "` — " (:option alt) "**")
                                 wids (when (seq (:witness_ids alt))
                                        [(str "  - **witnesses:** "
                                              (string/join ", "
                                                           (map #(str "`" (witness-label % witnesses sources placeholder show-private?) "`")
                                                                (sort (:witness_ids alt)))))])
                                 r-lines (format-reason-bullets (:reasons alt))]
                             (string/join "\n" (concat [header] wids r-lines))))
                         alts)]
        (str "## Rejected alternatives\n\n" (string/join "\n" entries))))))

(defn- render-diverge-notes
  [records sources redact-opts]
  (let [diverges (->> records
                      (mapcat (fn [rec]
                                (for [c (:citations rec)
                                      :when (= :diverge (:mode c))]
                                  {:node_id (:id rec)
                                   :citation (privacy/redact-provenance (attach-source-witness c sources)
                                                                        redact-opts)})))
                      (sort-by (juxt :node_id #(or (get-in % [:citation :source_id]) ""))))]
    (when (seq diverges)
      (let [entries (map (fn [{:keys [node_id citation]}]
                           (let [sid (or (:source_id citation) "unknown")
                                 header (str "- **`" node_id "` ↔ `" sid "`**"
                                             (when (true? (:redacted citation))
                                               " (redacted)"))
                                 path-line (when-let [p (:path citation)]
                                             [(str "  - **path:** `" p "`")])
                                 note-line (when (and (string? (:notes citation))
                                                      (not (string/blank? (:notes citation))))
                                             [(str "  - **note:** " (string/trim (:notes citation)))])
                                 r-lines (format-reason-bullets (:reasons citation))]
                             (string/join "\n" (concat [header] path-line note-line r-lines))))
                         diverges)]
        (str "## Divergence notes\n\n" (string/join "\n" entries))))))

(defn- render-collapsed-sections
  [collapsed-ids]
  (when (seq collapsed-ids)
    (str "## Collapsed empty sections\n\n"
         (string/join "\n" (map #(str "- `" % "`") (sort (distinct collapsed-ids)))))))

(defn render
  "Renders `rationale.md` from `resolved-ctx`, redacting all private witness
  paths and copyrighted excerpts unless `:show-private true`."
  ([resolved-ctx]
   (render resolved-ctx {}))
  ([resolved-ctx {:keys [show-private] :or {show-private false}}]
   (let [privacy-cfg (defaults/section :privacy)
         placeholder (:redacted_path_placeholder privacy-cfg)
         redact-opts {:show-private (true? show-private)}
         sources (or (:sources resolved-ctx) {})
         witnesses (or (:witnesses resolved-ctx) {})
         raw-records (or (:records resolved-ctx) [])
         redacted-records (mapv #(redact-record % sources redact-opts) raw-records)
         by-disp (group-by :disposition redacted-records)
         sections (remove nil?
                          [(render-included-rationale redacted-records)
                           (render-disposition-section "Omitted items" (get by-disp :omitted))
                           (render-disposition-section "Rejected items" (get by-disp :rejected))
                           (render-disposition-section "Superseded items" (get by-disp :superseded))
                           (render-rejected-alternatives redacted-records witnesses sources placeholder (true? show-private))
                           (render-diverge-notes redacted-records sources redact-opts)
                           (render-collapsed-sections (:collapsed_ids resolved-ctx))])
         body (if (seq sections)
                (str "# Rationale\n\n" (string/join "\n\n" sections) "\n")
                "# Rationale\n\nNo omitted items, rejected alternatives, divergence notes, or maintainer rationale entries were recorded.\n")]
     (if show-private
       body
       (scrub-private-paths body
                            (privacy/collect-private-paths sources witnesses raw-records)
                            placeholder)))))