#!/usr/bin/env bb

;; Build all host-supported `citena` runtime variants via `nix build`.

(require '[babashka.process :as proc]
         '[clojure.string :as str])

(defn- current-system
  []
  (let [{:keys [exit out err]}
        (proc/sh ["nix" "eval" "--impure" "--raw" "--expr" "builtins.currentSystem"])]
    (when-not (zero? exit)
      (binding [*out* *err*]
        (println "Failed to determine Nix system:" (str/trim err)))
      (System/exit exit))
    (str/trim out)))

(defn- variants-for-system
  [system]
  (cond-> ["citena-jvm"
           "citena-jvm-tiered1"
           "citena-custom-jdk"
           "citena-leyden"]
    (not= "x86_64-darwin" system) (conj "citena-graal")))

(let [system (current-system)
      variants (variants-for-system system)
      installables (mapv #(str ".#" %) variants)
      nix-args (into ["nix" "build" "--no-link" "--print-out-paths"]
                     (concat *command-line-args* installables))]
  (println "Building runtime variants for" system ":" (str/join ", " variants))
  (let [{:keys [exit out err]} (proc/sh nix-args)]
    (when-not (str/blank? err)
      (binding [*out* *err*]
        (print err)
        (flush)))
    (when-not (zero? exit)
      (System/exit exit))
    (doseq [[variant path] (map vector variants (str/split-lines (str/trim out)))]
      (println (format "%-20s %s" variant path)))))
