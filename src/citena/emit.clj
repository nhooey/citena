(ns citena.emit
  "Pure multi-output projection orchestrator returning a deterministic sorted map
  `{relative-path -> utf8-content}` with strict path normalization, traversal
  rejection, duplicate-path detection, `:primary-output`, and `:projectors`
  extension seams."
  (:require
   [citena.defaults :as defaults]
   [citena.emit.citations-md :as emit-citations]
   [citena.emit.markdown :as emit-md]
   [citena.emit.provenance :as emit-prov]
   [citena.emit.rationale :as emit-rat]
   [citena.path :as path]
   [citena.result :as result]))

(defn normalize-relative-path
  "Validates and normalizes a relative emitted artifact path, rejecting empty
  paths, leading slashes, Windows drive prefixes, NUL bytes, trailing slashes,
  and `..` traversal segments.

  Returns a `citena.result` envelope holding the normalized POSIX path string."
  [raw-path]
  (path/normalize-relative-path raw-path
                                {:invalid-code :emit/invalid-path
                                 :escape-code :emit/escaping-path
                                 :nul-code :emit/invalid-path
                                 :label "Emitted path"
                                 :reject-directory-suffix? true}))

(defn- merge-checked-outputs
  [acc entries]
  (reduce
   (fn [state [raw-path content]]
     (let [path-res (normalize-relative-path raw-path)]
       (cond
         (result/err? path-res)
         (update state :errors into (:errors path-res))

         (not (string? content))
         (update state :errors conj
                 (result/error :emit/invalid-content
                               (str "Emitted content for " (:value path-res) " must be a UTF-8 string")
                               [(:value path-res)]))

         (contains? (:files state) (:value path-res))
         (update state :errors conj
                 (result/error :emit/duplicate-path
                               (str "Duplicate emitted output path: " (:value path-res))
                               [(:value path-res)]))

         :else
         (assoc-in state [:files (:value path-res)] content))))
   acc
   entries))

(defn- run-projectors
  [projectors resolved-ctx]
  (reduce
   (fn [state [idx projector]]
     (if-not (ifn? projector)
       (update state :errors conj
               (result/error :emit/invalid-projector
                             "Projector must be callable"
                             [:projectors idx]))
       (let [out (projector resolved-ctx)]
         (cond
           (nil? out) state
           (not (map? out))
           (update state :errors conj
                   (result/error :emit/invalid-projector-output
                                 "Projector must return a map of {relative-path utf8-content}"
                                 [:projectors idx]))
           :else
           (update state :entries into (sort-by (comp str key) out))))))
   {:entries [] :errors []}
   (map-indexed vector projectors)))

(defn emit
  "Purely projects `resolved-ctx` into a deterministic sorted map
  `{relative-path -> utf8-content}` without touching disk or network.

  Options:
  - `:primary-output` — optional `{:path \"SKILL.md\" :transform (fn [md ctx] md)}`.
  - `:emit-primary?` — emit primary Markdown document when true (default `true`).
  - `:emit-rationale?` — emit `rationale.md` when true (default `true`).
  - `:emit-provenance?` — emit `provenance.yaml` when true (default `true`).
  - `:emit-citations-md?` — emit GitHub-native `CITATIONS.md` from `:view-model` when true (default `false`).
  - `:rationale-path` — override default `rationale.md` path.
  - `:provenance-path` — override default `provenance.yaml` path.
  - `:citations-md-path` — override default `CITATIONS.md` path.
  - `:view-model` — validated `:citena/ViewModel` required when `:emit-citations-md?` is true.
  - `:projectors` — vector/seq of `(fn [resolved-ctx] {rel-path utf8-str})`.
  - `:show-private` — disable `citena.privacy` redaction when true (default `false`).
  - `:parsers` — optional format-indexed `citena.parser/ContentParser` map forwarded to `emit.markdown/render`."
  ([resolved-ctx]
   (emit resolved-ctx {}))
  ([resolved-ctx {:keys [primary-output emit-primary? emit-rationale? emit-provenance?
                         emit-citations-md?
                         rationale-path provenance-path citations-md-path
                         view-model
                         projectors show-private parsers]
                  :or {emit-primary? true
                       emit-rationale? true
                       emit-provenance? true
                       emit-citations-md? false
                       projectors []
                       show-private false}}]
   (let [emit-cfg (defaults/section :emit)
         primary-path (or (:path primary-output) (:primary_filename emit-cfg))
         primary-transform (:transform primary-output)
         rat-path (or rationale-path (:rationale_filename emit-cfg))
         prov-path (or provenance-path (:provenance_filename emit-cfg))
         cit-path (or citations-md-path (:citations_filename emit-cfg))
         transform-err (when (and (some? primary-transform) (not (ifn? primary-transform)))
                         (result/error :emit/invalid-transform
                                       ":primary-output :transform must be callable"
                                       [:primary-output :transform]))]
     (if (some? transform-err)
       (result/errors [transform-err])
       (let [primary-entry (when emit-primary?
                             (let [md (emit-md/render resolved-ctx {:parsers parsers})
                                   final-md (if primary-transform
                                              (primary-transform md resolved-ctx)
                                              md)]
                               [primary-path final-md]))
             rat-entry (when emit-rationale?
                         [rat-path (emit-rat/render resolved-ctx {:show-private show-private})])
             prov-report (when emit-provenance?
                           (emit-prov/build-report resolved-ctx {:show-private show-private}))
             prov-val-res (when emit-provenance?
                            (emit-prov/validate-report prov-report))
             prov-entry (when (and emit-provenance? (result/ok? prov-val-res))
                          [prov-path (emit-prov/render-report prov-report)])
             vm (when emit-citations-md?
                  (or view-model (:view_model resolved-ctx)))
             cit-res (when emit-citations-md?
                       (if (some? vm)
                         (emit-citations/render-result vm {:show-private show-private})
                         (result/err :emit/missing-view-model
                                     ":emit-citations-md? requires a validated :view-model"
                                     [:citations-md])))
             cit-entry (when (and emit-citations-md? (result/ok? cit-res))
                         [cit-path (:value cit-res)])
             proj-outcome (run-projectors projectors resolved-ctx)
             built-entries (cond-> []
                             (some? primary-entry) (conj primary-entry)
                             (some? rat-entry) (conj rat-entry)
                             (some? prov-entry) (conj prov-entry)
                             (some? cit-entry) (conj cit-entry)
                             (seq (:entries proj-outcome)) (into (:entries proj-outcome)))
             base-errors (cond-> []
                           prov-val-res (into (result/errors-at prov-val-res [:provenance]))
                           (and cit-res (result/err? cit-res))
                           (into (if (= :emit/missing-view-model (-> cit-res :errors first :code))
                                   (:errors cit-res)
                                   (result/errors-at cit-res [:citations-md])))
                           (seq (:errors proj-outcome)) (into (:errors proj-outcome)))
             merged (merge-checked-outputs {:files (sorted-map)
                                            :errors base-errors}
                                           built-entries)]
         (if (seq (:errors merged))
           (result/errors (:errors merged))
           (result/ok (:files merged))))))))