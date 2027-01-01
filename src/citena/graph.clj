(ns citena.graph
  "Internal delegation facade over `citena.epistemic.graph`.

  Retained so existing callers and tests referencing `citena.graph` delegate
  cleanly to the Epistemic Graph boundary without duplicating validation or
  query logic."
  (:require
   [citena.epistemic.graph :as epistemic]))

(defn normalize-source-witness
  "Returns `witness` with `:witness_id` defaulted to `source-id` when omitted."
  [source-id witness]
  (epistemic/normalize-source-witness source-id witness))

(defn validate-graph
  "Delegates to `citena.epistemic.graph/validate-graph`."
  ([graph]
   (epistemic/validate-graph graph))
  ([graph opts]
   (epistemic/validate-graph graph opts)))

(defn ground-closure
  "Delegates to `citena.epistemic.graph/ground-closure`."
  ([graph]
   (epistemic/ground-closure graph))
  ([graph opts]
   (epistemic/ground-closure graph opts)))

(defn node-ground-closure
  "Delegates to `citena.epistemic.graph/node-ground-closure`."
  ([graph node-id]
   (epistemic/node-ground-closure graph node-id))
  ([graph node-id opts]
   (epistemic/node-ground-closure graph node-id opts)))

(defn reasoning-breadcrumbs
  "Delegates to `citena.epistemic.graph/reasoning-breadcrumbs`."
  ([graph node-id]
   (epistemic/reasoning-breadcrumbs graph node-id))
  ([graph node-id opts]
   (epistemic/reasoning-breadcrumbs graph node-id opts)))

(defn author-clusters
  "Delegates to `citena.epistemic.graph/author-clusters`."
  ([graph]
   (epistemic/author-clusters graph))
  ([graph opts]
   (epistemic/author-clusters graph opts)))

(defn first-party-frontier
  "Delegates to `citena.epistemic.graph/first-party-frontier`."
  ([graph]
   (epistemic/first-party-frontier graph))
  ([graph opts]
   (epistemic/first-party-frontier graph opts)))

(defn blast-radius
  "Delegates to `citena.epistemic.graph/blast-radius`."
  ([graph target-id]
   (epistemic/blast-radius graph target-id))
  ([graph target-id opts]
   (epistemic/blast-radius graph target-id opts)))

(defn claim-source-pairs
  "Delegates to `citena.epistemic.graph/claim-source-pairs`."
  ([graph]
   (epistemic/claim-source-pairs graph))
  ([graph opts]
   (epistemic/claim-source-pairs graph opts)))

(defn unused-witnesses
  "Delegates to `citena.epistemic.graph/unused-witnesses`."
  ([graph]
   (epistemic/unused-witnesses graph))
  ([graph opts]
   (epistemic/unused-witnesses graph opts)))
