(ns citena.emit
  "Pure multi-output projection orchestrator returning a deterministic sorted map
  `{relative-path -> utf8-content}` with strict path normalization, traversal
  rejection, duplicate-path detection, `:primary-output`, and `:projectors`
  extension seams."
  (:require
   [citena.defaults :as defaults]
   [citena.emit.markdown :as emit-md]
   [citena.emit.provenance :as emit-prov]
   [citena.emit.rationale :as emit-rat]
   [citena.result :as result]
   [clojure.string :as string]))

(defn normalize-relative-path
  "Validates and normalizes a relative emitted artifact path, rejecting empty
  paths, leading slashes, Windows drive prefixes, NUL bytes, trailing slashes,
  and `..` traversal segments.

  Returns a `citena.result` envelope holding the normalized POSIX path string."
  [raw-path]
  (cond
    (not (string? raw-path))
    (result/err :emit/invalid-path
                (str "Emitted path must be a string, got " (pr-str raw-path)))

    (string/blank? raw-path)
    (result/err :emit/invalid-path "Emitted path must not be blank")

    (re-find #"[\r\n]" raw-path)
    (result/err :emit/invalid-path "Emitted path must not contain control characters")

    (neg? (.indexOf ^String raw-path 0))
    (let [posix (string/replace raw-path "\\" "/")]
      (cond
        (string/starts-with? posix "/")
        (result/err :emit/escaping-path
                    (str "Emitted path must be relative, not absolute: " raw-path))

        (re-find #"^[A-Za-z]:" posix)
        (result/err :emit/escaping-path
                    (str "Emitted path must not contain a drive prefix: " raw-path))

        (or (string/ends-with? posix "/")
            (= "." posix)
            (string/ends-with? posix "/."))
        (result/err :emit/invalid-path
                    (str "Emitted path must reference a file, not a directory: " raw-path))

        :else
        (let [segments (string/split posix #"/+")
              has-traversal? (boolean (some #(= ".." %) segments))
              cleaned (vec (remove #(or (empty? %) (= "." %)) segments))]
          (cond
            has-traversal?
            (result/err :emit/escaping-path
                        (str "Emitted path must not traverse parent directories (..): " raw-path))

            (empty? cleaned)
            (result/err :emit/invalid-path
                        (str "Emitted path resolves to empty relative path: " raw-path))

            :else
            (result/ok (string/join "/" cleaned))))))

    :else
    (result/err :emit/invalid-path "Emitted path must not contain NUL bytes")))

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
  - `:emit-rationale?` — emit `RATIONALE.md` when true (default `true`).
  - `:emit-provenance?` — emit `PROVENANCE.json` when true (default `true`).
  - `:rationale-path` — override default `RATIONALE.md` path.
  - `:provenance-path` — override default `PROVENANCE.json` path.
  - `:projectors` — vector/seq of `(fn [resolved-ctx] {rel-path utf8-str})`.
  - `:show-private` — disable `citena.privacy` redaction when true (default `false`).
  - `:parser` — optional `MarkdownParser` instance forwarded to `emit.markdown/render`."
  ([resolved-ctx]
   (emit resolved-ctx {}))
  ([resolved-ctx {:keys [primary-output emit-primary? emit-rationale? emit-provenance?
                         rationale-path provenance-path projectors show-private parser]
                  :or {emit-primary? true
                       emit-rationale? true
                       emit-provenance? true
                       projectors []
                       show-private false}}]
   (let [emit-cfg (defaults/section :emit)
         primary-path (or (:path primary-output) (:primary_filename emit-cfg))
         primary-transform (:transform primary-output)
         rat-path (or rationale-path (:rationale_filename emit-cfg))
         prov-path (or provenance-path (:provenance_filename emit-cfg))
         transform-err (when (and (some? primary-transform) (not (ifn? primary-transform)))
                         (result/error :emit/invalid-transform
                                       ":primary-output :transform must be callable"
                                       [:primary-output :transform]))]
     (if (some? transform-err)
       (result/errors [transform-err])
       (let [primary-entry (when emit-primary?
                             (let [md (emit-md/render resolved-ctx {:parser parser})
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
                          [prov-path (emit-prov/render resolved-ctx {:show-private show-private})])
             proj-outcome (run-projectors projectors resolved-ctx)
             built-entries (cond-> []
                             (some? primary-entry) (conj primary-entry)
                             (some? rat-entry) (conj rat-entry)
                             (some? prov-entry) (conj prov-entry)
                             (seq (:entries proj-outcome)) (into (:entries proj-outcome)))
             merged (merge-checked-outputs {:files (sorted-map)
                                            :errors (into (if (and prov-val-res (result/err? prov-val-res))
                                                            (:errors (result/map-error-path prov-val-res [:provenance]))
                                                            [])
                                                          (:errors proj-outcome))}
                                           built-entries)]
         (if (seq (:errors merged))
           (result/errors (:errors merged))
           (result/ok (:files merged))))))))