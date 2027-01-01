(ns citena.emit.html
  "Pure static HTML viewer emitter consuming validated `:citena/ViewModel` data
  structures and staged ClojureScript viewer classpath assets
  (`citena/viewer/{index.html,single-file.html,viewer.js,viewer.css}`).

  Performs zero filesystem writes, network I/O, or epistemic-graph evaluation."
  (:require
   [citena.hash :as hash]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.java.io :as io]
   [clojure.string :as string]))

(def ^:private index-template-resource "citena/viewer/index.html")
(def ^:private single-file-template-resource "citena/viewer/single-file.html")
(def ^:private viewer-js-resource "citena/viewer/viewer.js")
(def ^:private viewer-css-resource "citena/viewer/viewer.css")

(def ^:private default-title "Citena Provenance Viewer")

(def ^:private template-token-re
  #"\{\{(TITLE|VIEWER_CSS|VIEW_MODEL_JSON|VIEWER_JS)\}\}")

(defn escape-html
  "Escapes HTML special characters for safe interpolation inside HTML text or
  attributes."
  [s]
  (-> (str s)
      (string/replace "&" "&amp;")
      (string/replace "<" "&lt;")
      (string/replace ">" "&gt;")
      (string/replace "\"" "&quot;")
      (string/replace "'" "&#39;")))

(defn escape-script-json
  "Escapes a JSON string for safe embedding inside an HTML
  `<script id=\"citena-view-model\" type=\"application/json\">` element while
  remaining valid RFC 8259 JSON.

  Replaces `</` with `<\\/`, `<!--` with `\\u003c!--`, and U+2028/U+2029 line
  separators with their JSON Unicode escapes so untrusted text inside claims
  or quotes cannot close the enclosing `<script>` tag."
  [json-str]
  (-> (str json-str)
      (string/replace "</" "<\\/")
      (string/replace "<!--" "\\u003c!--")
      (string/replace "\u2028" "\\u2028")
      (string/replace "\u2029" "\\u2029")))

(defn- escape-inline-style
  [css-str]
  (string/replace (str css-str) #"(?i)</style" "<\\/style"))

(defn- escape-inline-script
  [js-str]
  (string/replace (str js-str) #"(?i)</script" "<\\/script"))

(defn- render-template
  "Single-pass template placeholder substitution so replacement payloads are
  never re-scanned for `{{...}}` tokens."
  [template values]
  (string/replace template template-token-re (fn [[_ k]] (get values k ""))))

(defn- read-resource-utf8
  [resource-path]
  (when-let [url (io/resource resource-path)]
    (slurp url :encoding "UTF-8")))

(defn- resolve-asset
  [opts opt-key resource-path]
  (if (contains? opts opt-key)
    (get opts opt-key)
    (read-resource-utf8 resource-path)))

(defn load-viewer-assets
  "Loads the HTML viewer templates (`index.html`, `single-file.html`) and
  precompiled static viewer bundle (`viewer.js`, `viewer.css`) from classpath
  resources, honoring optional `:index-template`, `:single-file-template`,
  `:viewer-js`, and `:viewer-css` overrides in `opts`.

  Returns a `citena.result` envelope."
  ([]
   (load-viewer-assets {}))
  ([opts]
   (let [index-tpl (resolve-asset opts :index-template index-template-resource)
         single-tpl (resolve-asset opts :single-file-template single-file-template-resource)
         viewer-js (resolve-asset opts :viewer-js viewer-js-resource)
         viewer-css (resolve-asset opts :viewer-css viewer-css-resource)
         missing (cond-> []
                   (not (string? index-tpl)) (conj index-template-resource)
                   (not (string? single-tpl)) (conj single-file-template-resource)
                   (not (string? viewer-js)) (conj viewer-js-resource)
                   (not (string? viewer-css)) (conj viewer-css-resource))]
     (if (seq missing)
       (result/err :emit/missing-viewer-assets
                   (str "Missing staged viewer classpath resource(s): "
                        (string/join ", " missing)))
       (result/ok {:index-template index-tpl
                   :single-file-template single-tpl
                   :viewer-js viewer-js
                   :viewer-css viewer-css})))))

(defn- normalize-view-model
  [view-model]
  (if (and (map? view-model) (contains? view-model "schema_version"))
    (schema/decode :citena/ViewModel view-model)
    view-model))

(defn- validate-view-model
  [view-model]
  (if-not (map? view-model)
    (result/err :emit/invalid-view-model "View model must be a map")
    (schema/validate :citena/ViewModel (normalize-view-model view-model))))

(defn- resolve-title
  [view-model opts]
  (let [explicit (:title opts)
        doc-title (get-in view-model [:document :title])
        doc-id (get-in view-model [:document :id])]
    (cond
      (and (string? explicit) (not (string/blank? explicit))) (string/trim explicit)
      (and (string? doc-title) (not (string/blank? doc-title))) (string/trim doc-title)
      (and (string? doc-id) (not (string/blank? doc-id))) (string/trim doc-id)
      :else default-title)))

(defn- resolve-canonical-json
  [validated-vm opts]
  (if (and (string? (:view-model-json opts))
           (not (string/blank? (:view-model-json opts))))
    (string/trimr (:view-model-json opts))
    (hash/canonical-json validated-vm)))

(defn render-index-html
  "Renders the multi-file `index.html` document referencing `./viewer.css` and
  `./viewer.js` from `resources/citena/viewer/index.html`."
  ([view-model]
   (render-index-html view-model {}))
  ([view-model opts]
   (let [tpl (resolve-asset opts :index-template index-template-resource)]
     (if-not (string? tpl)
       (result/err :emit/missing-viewer-assets
                   (str "Missing staged viewer classpath resource(s): " index-template-resource))
       (result/ok
        (render-template tpl {"TITLE" (escape-html (resolve-title view-model opts))}))))))

(defn render-single-file
  "Validates `view-model` against `:citena/ViewModel`, loads the precompiled
  viewer bundle, and emits a self-contained single HTML document with inline
  CSS, `</`-escaped `<script id=\"citena-view-model\" type=\"application/json\">`,
  and inline ClojureScript viewer JS.

  Returns a `citena.result` envelope holding the HTML string."
  ([view-model]
   (render-single-file view-model {}))
  ([view-model opts]
   (result/let-ok [validated (validate-view-model view-model)
                   {:keys [single-file-template viewer-js viewer-css]} (load-viewer-assets opts)]
     (let [canonical-json (resolve-canonical-json validated opts)
           html (render-template
                 single-file-template
                 {"TITLE" (escape-html (resolve-title validated opts))
                  "VIEWER_CSS" (escape-inline-style viewer-css)
                  "VIEW_MODEL_JSON" (escape-script-json canonical-json)
                  "VIEWER_JS" (escape-inline-script viewer-js)})]
       (result/ok html)))))

(defn render-directory
  "Validates `view-model` against `:citena/ViewModel`, loads the precompiled
  viewer bundle, and returns a deterministic sorted map of static site files:
  `{\"index.html\" ... \"view-model.json\" ... \"viewer.css\" ... \"viewer.js\" ...}`
  inside a `citena.result` envelope."
  ([view-model]
   (render-directory view-model {}))
  ([view-model opts]
   (result/let-ok [validated (validate-view-model view-model)
                   {:keys [index-template viewer-js viewer-css]} (load-viewer-assets opts)]
     (let [canonical-json (resolve-canonical-json validated opts)
           index-html (render-template
                       index-template
                       {"TITLE" (escape-html (resolve-title validated opts))})]
       (result/ok
        (sorted-map
         "index.html" index-html
         "view-model.json" (str canonical-json "\n")
         "viewer.css" viewer-css
         "viewer.js" viewer-js))))))
