(ns citena.emit.markdown
  "Pure primary Markdown emitter converting an assembled `citena.compose`
  context into clean agent-facing Markdown with valid ATX headings, zero
  `maintainer` reasons, and zero inline hashes or border selectors."
  (:require
   [citena.compose :as compose]
   [citena.result :as result]
   [clojure.string :as string]))

(defn- normalize-body-atx
  [text parsers]
  (if (or (nil? text) (string/blank? text))
    ""
    (let [opts (cond-> {:normalize-atx? true}
                 (some? parsers) (assoc :parsers parsers))
          res (compose/rebase-headings text 0 opts)]
      (if (result/ok? res)
        (:value res)
        text))))

(defn render
  "Renders an assembled `resolved-ctx` (from `citena.compose/assemble`) into
  the primary composed Markdown document string with valid ATX headings and a
  single trailing newline (or `\"\"` when all sections collapsed)."
  ([resolved-ctx]
   (render resolved-ctx {}))
  ([resolved-ctx {:keys [parsers]}]
   (let [tree (or (:tree resolved-ctx) [])
         render-opts {:body-fn #(normalize-body-atx % parsers)
                      :trim-title? true}
         blocks (->> tree
                     (map #(compose/render-assembled-node % render-opts))
                     (remove string/blank?)
                     vec)]
     (if (empty? blocks)
       ""
       (str (string/join "\n\n" blocks) "\n")))))