(ns citena.frontend
  "Pure, side-effect-free authoring frontend ingestion protocol (`Frontend`) and
  immutable built-in frontend registry (`:yaml-tree`, `:manifests`).

  Frontends lower domain authoring trees `{relative-path utf8-string-or-bytes}`
  into canonical `citena` project inputs `{:works :sources :witnesses :citations
  :ir :ledgers :watch}` (all keys optional) in memory. Machine-generated
  `synth.lock.json` and `:defaults` configuration overrides remain loaded
  outside `Frontend/lower-project` by `citena.api/load-project`."
  (:require
   [citena.frontends.manifests :as manifests]
   [citena.frontends.yaml-tree :as yaml-tree]
   [citena.result :as result])
  (:import
   (citena.frontends.manifests ManifestsFrontend)
   (citena.frontends.yaml_tree YamlTreeFrontend)))

(defprotocol Frontend
  "Pure authoring frontend lowering in-memory raw project files into canonical
  `citena` project inputs."
  (frontend-id [frontend]
    "Returns the canonical keyword identifier for `frontend` (e.g., `:yaml-tree`,
    `:manifests`, or a downstream domain frontend keyword).")
  (lower-project [frontend raw-files opts]
    "Lowers immutable map `{relative-path utf8-string-or-bytes}` under `opts`
    into a `citena.result` holding `{:works :sources :witnesses :citations :ir
    :ledgers :watch}` (all keys optional), carrying structured source-path
    error locations on malformed inputs."))

(extend-protocol Frontend
  YamlTreeFrontend
  (frontend-id [_] :yaml-tree)
  (lower-project [_ raw-files opts]
    (yaml-tree/lower-project-files raw-files opts))

  ManifestsFrontend
  (frontend-id [_] :manifests)
  (lower-project [_ raw-files opts]
    (manifests/lower-project-files raw-files opts)))

(defn default-frontends
  "Returns the immutable built-in authoring frontend registry
  `{:yaml-tree ... :manifests ...}`."
  []
  {:yaml-tree (yaml-tree/frontend)
   :manifests (manifests/frontend)})

(defn resolve-frontends
  "Resolves the effective immutable frontend registry by merging caller
  `:frontends` over `default-frontends`."
  ([]
   (default-frontends))
  ([opts]
   (let [base (default-frontends)
         overrides (:frontends opts)]
     (if (map? overrides)
       (merge base overrides)
       base))))

(defn infer-frontend-id
  "Infers the built-in frontend ID from the keys of `raw-files` (`:yaml-tree`
  when a Hybrid B or IR document file is present, otherwise `:manifests`)."
  [raw-files]
  (if (and (map? raw-files)
           (some #(contains? raw-files %)
                 ["document.yaml" "document.yml" "ir.yaml" "ir.yml" "ir.json"]))
    :yaml-tree
    :manifests))

(defn lookup-frontend
  "Resolves `frontend-or-id` (a `Frontend` instance, keyword, or string)
  against `frontends`, failing closed with `:frontend/unknown-frontend` or
  `:frontend/invalid-frontend`."
  [frontends frontend-or-id]
  (cond
    (satisfies? Frontend frontend-or-id)
    (result/ok frontend-or-id)

    (or (keyword? frontend-or-id) (string? frontend-or-id))
    (let [fid (keyword frontend-or-id)
          fe (when (map? frontends) (get frontends fid))]
      (cond
        (nil? fe)
        (result/err :frontend/unknown-frontend
                    (str "Unknown authoring frontend: " (name fid)
                         " (registered: " (pr-str (sort (keys frontends))) ")")
                    [:frontend])

        (not (satisfies? Frontend fe))
        (result/err :frontend/invalid-frontend
                    (str "Registered frontend " (name fid) " does not implement citena.frontend/Frontend")
                    [:frontends fid])

        :else
        (result/ok fe)))

    :else
    (result/err :frontend/invalid-frontend
                (str "Frontend must be a citena.frontend/Frontend instance or keyword id, got "
                     (pr-str frontend-or-id))
                [:frontend])))

(defn lower-raw-files
  "Lowers `raw-files` through the resolved `Frontend` (from `:frontend` in
  `opts` or inferred via `infer-frontend-id`), returning a `citena.result`
  holding `{:frontend-id kw :lowered map}`."
  ([raw-files]
   (lower-raw-files raw-files {}))
  ([raw-files opts]
   (if-not (map? raw-files)
     (result/err :frontend/invalid-raw-files
                 "Project :raw-files must be a map of {relative-path utf8-string-or-bytes}"
                 [:raw-files])
     (let [frontends (resolve-frontends opts)
           requested (or (:frontend opts) (infer-frontend-id raw-files))]
       (result/let-ok [fe (lookup-frontend frontends requested)
                       lowered (lower-project fe raw-files opts)]
         (if-not (map? lowered)
           (result/err :frontend/invalid-output
                       (str "Frontend " (pr-str (frontend-id fe))
                            " must return a lowered project map from lower-project")
                       [:frontend])
           (result/ok {:frontend-id (frontend-id fe)
                       :lowered lowered})))))))
