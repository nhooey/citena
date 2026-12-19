(ns citena.emit.markdown
  "Pure primary Markdown emitter converting an assembled `citena.compose`
  context into clean agent-facing Markdown with valid ATX headings, zero
  `maintainer` reasons, and zero inline hashes or border selectors."
  (:require
   [citena.compose :as compose]
   [citena.result :as result]
   [clojure.string :as string]))

(defn- atx-heading
  [level title]
  (let [clamped (max 1 (min 6 (long (or level 1))))]
    (str (apply str (repeat clamped \#)) " " (string/trim title))))

(defn- normalize-body-atx
  [text parser]
  (if (or (nil? text) (string/blank? text))
    ""
    (let [opts (cond-> {:normalize-atx? true}
                 (some? parser) (assoc :parser parser))
          res (compose/rebase-headings text 0 opts)]
      (if (result/ok? res)
        (:value res)
        text))))

(defn- render-node
  [node parser]
  (let [kind (:kind node)
        level (or (:level node) 1)
        title (:title node)
        body (normalize-body-atx (:rendered node) parser)
        children (:children node)
        sep (or (:separator node) "\n\n")
        heading (when (and (contains? #{:section :combine :synthesize} kind)
                           (some? title)
                           (not (string/blank? title)))
                  (atx-heading level title))
        rendered-children (->> children
                               (map #(render-node % parser))
                               (remove string/blank?)
                               vec)
        parts (cond-> []
                (some? heading) (conj heading)
                (not (string/blank? body)) (conj body)
                (seq rendered-children) (conj (string/join sep rendered-children)))]
    (string/join "\n\n" parts)))

(defn render
  "Renders an assembled `resolved-ctx` (from `citena.compose/assemble`) into
  the primary composed Markdown document string with valid ATX headings and a
  single trailing newline (or `\"\"` when all sections collapsed)."
  ([resolved-ctx]
   (render resolved-ctx {}))
  ([resolved-ctx {:keys [parser]}]
   (let [tree (or (:tree resolved-ctx) [])
         blocks (->> tree
                     (map #(render-node % parser))
                     (remove string/blank?)
                     vec)]
     (if (empty? blocks)
       ""
       (str (string/join "\n\n" blocks) "\n")))))