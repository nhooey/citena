(ns citena.shell.http-server
  "Thin, GraalVM-safe local read-only HTTP server backed by JDK 25
  `com.sun.net.httpserver.HttpServer`.

  Instantiates `HttpServer` lazily inside `start-server!` (never at namespace
  load time) so GraalVM `native-image` with
  `--initialize-at-run-time=sun.net.httpserver,com.sun.net.httpserver` never
  captures build-time socket or selector state."
  (:require
   [citena.result :as result]
   [clojure.string :as string])
  (:import
   (com.sun.net.httpserver Headers HttpExchange HttpHandler HttpServer)
   (java.io IOException)
   (java.net InetAddress InetSocketAddress UnknownHostException)
   (java.nio.charset StandardCharsets)
   (java.util.concurrent CountDownLatch ExecutorService Executors ThreadFactory)
   (java.util.concurrent.atomic AtomicBoolean AtomicInteger)))

(set! *warn-on-reflection* true)

(def default-bind
  "Default loopback bind host for `citena serve`."
  "127.0.0.1")

(def default-port
  "Default TCP port for `citena serve` (pass `0` for an ephemeral OS port)."
  8080)

(def content-security-policy
  "Strict read-only Content-Security-Policy header applied to every response."
  "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; connect-src 'self'; img-src 'self' data:")

(def ^:private allowed-methods
  #{"GET" "HEAD"})

(def ^:private not-found-bytes
  (.getBytes "Not Found\n" StandardCharsets/UTF_8))

(def ^:private method-not-allowed-bytes
  (.getBytes "Method Not Allowed\n" StandardCharsets/UTF_8))

(defn- strip-ipv6-brackets
  [host]
  (let [trimmed (string/trim (str host))]
    (if (and (string/starts-with? trimmed "[")
             (string/ends-with? trimmed "]"))
      (subs trimmed 1 (dec (count trimmed)))
      trimmed)))

(defn validate-bind-address
  "Validates `bind-host` and enforces the fail-closed loopback guardrail unless
  `allow-non-loopback?` is explicitly `true`.

  Returns a `citena.result` holding `{:host str :address InetAddress
  :loopback? bool}` or an error (`:serve/invalid-bind` or
  `:serve/non-loopback-refused`)."
  [bind-host allow-non-loopback?]
  (let [raw (if (string? bind-host) (strip-ipv6-brackets bind-host) "")]
    (if (string/blank? raw)
      (result/err :serve/invalid-bind "Bind address must not be blank")
      (try
        (let [^"[Ljava.net.InetAddress;" addrs (InetAddress/getAllByName raw)
              all-loopback? (and (pos? (alength addrs))
                                 (every? (fn [^InetAddress a] (.isLoopbackAddress a)) addrs))]
          (if (or (true? allow-non-loopback?) all-loopback?)
            (result/ok {:host raw
                        :address (aget addrs 0)
                        :loopback? all-loopback?})
            (result/err :serve/non-loopback-refused
                        (str "Refusing to bind non-loopback address " (pr-str raw)
                             " without explicit --allow-non-loopback"))))
        (catch UnknownHostException ex
          (result/err :serve/invalid-bind
                      (str "Unable to resolve bind address " (pr-str raw) ": " (.getMessage ex))))))))

(defn validate-port
  "Validates that `port` is an integer in `[0, 65535]`, returning a
  `citena.result` envelope."
  [port]
  (if (and (integer? port) (<= 0 (long port) 65535))
    (result/ok (int port))
    (result/err :serve/invalid-port
                (str "Port must be an integer between 0 and 65535, got: " (pr-str port)))))

(def ^:private route-specs
  [["/" "index.html" "text/html; charset=utf-8"]
   ["/index.html" "index.html" "text/html; charset=utf-8"]
   ["/viewer.js" "viewer.js" "application/javascript; charset=utf-8"]
   ["/viewer.css" "viewer.css" "text/css; charset=utf-8"]
   ["/view-model.json" "view-model.json" "application/json; charset=utf-8"]])

(defn build-route-table
  "Builds the exact allowlisted path-to-bytes route map from a rendered viewer
  directory map (`{\"index.html\" ... \"viewer.js\" ... \"viewer.css\" ...
  \"view-model.json\" ...}`).

  Returns a `citena.result` envelope."
  [files-map]
  (if-not (map? files-map)
    (result/err :serve/invalid-assets "Rendered viewer assets must be a map")
    (let [missing (into []
                        (keep (fn [[_ file-key _]]
                                (when-not (string? (get files-map file-key))
                                  file-key)))
                        route-specs)]
      (if (seq missing)
        (result/err :serve/invalid-assets
                    (str "Missing required rendered viewer asset(s): "
                         (string/join ", " (distinct missing))))
        (result/ok
         (into {}
               (map (fn [[path file-key content-type]]
                      (let [^String body (get files-map file-key)]
                        [path {:content-type content-type
                               :bytes (.getBytes body StandardCharsets/UTF_8)}])))
               route-specs))))))

(defn- apply-security-headers!
  [^Headers headers ^String content-type]
  (.set headers "Content-Security-Policy" content-security-policy)
  (.set headers "X-Content-Type-Options" "nosniff")
  (.set headers "Cache-Control" "no-store")
  (.set headers "Referrer-Policy" "no-referrer")
  (.set headers "Content-Type" content-type))

(defn- send-response!
  [^HttpExchange exchange status ^String content-type ^bytes body head-only? extra-headers]
  (let [headers (.getResponseHeaders exchange)]
    (apply-security-headers! headers content-type)
    (doseq [[k v] extra-headers]
      (.set headers ^String k ^String v))
    (if head-only?
      (do
        (.set headers "Content-Length" (str (alength body)))
        (.sendResponseHeaders exchange (int status) -1))
      (do
        (.sendResponseHeaders exchange (int status) (long (alength body)))
        (with-open [os (.getResponseBody exchange)]
          (.write os body))))))

(defn- drain-request-body!
  [^HttpExchange exchange]
  (try
    (with-open [is (.getRequestBody exchange)]
      (when is
        (.skip is Long/MAX_VALUE)))
    (catch IOException _ nil)))

(defn- make-handler
  [route-table]
  (reify HttpHandler
    (handle [_ exchange]
      (let [^HttpExchange exchange exchange]
        (try
          (drain-request-body! exchange)
          (let [method (string/upper-case (or (.getRequestMethod exchange) ""))
                head? (= "HEAD" method)
                uri (.getRequestURI exchange)
                raw-path (when uri (.getRawPath uri))
                norm-path (when uri (.getPath uri))]
            (cond
              (not (contains? allowed-methods method))
              (send-response! exchange 405 "text/plain; charset=utf-8"
                              method-not-allowed-bytes false
                              {"Allow" "GET, HEAD"})

              (and (some? raw-path)
                   (= raw-path norm-path)
                   (contains? route-table raw-path))
              (let [{:keys [content-type bytes]} (get route-table raw-path)]
                (send-response! exchange 200 content-type bytes head? nil))

              :else
              (send-response! exchange 404 "text/plain; charset=utf-8"
                              not-found-bytes head? nil)))
          (finally
            (.close exchange)))))))

(defn- make-daemon-executor
  []
  (let [counter (AtomicInteger. 0)
        factory (reify ThreadFactory
                  (newThread [_ runnable]
                    (let [t (Thread. ^Runnable runnable (str "citena-http-" (.incrementAndGet counter)))]
                      (.setDaemon t true)
                      t)))]
    (Executors/newFixedThreadPool 4 factory)))

(defn- format-url
  [^String host ^long port]
  (let [bracketed (if (and (string/includes? host ":")
                           (not (string/starts-with? host "[")))
                    (str "[" host "]")
                    host)]
    (str "http://" bracketed ":" port "/")))

(defn start-server!
  "Lazily instantiates and starts a read-only JDK 25 `HttpServer` serving the
  exact allowlisted viewer paths (`/`, `/index.html`, `/viewer.js`,
  `/viewer.css`, `/view-model.json`).

  Options:
  - `:bind` — bind address (default `\"127.0.0.1\"`).
  - `:port` — TCP port `0..65535` (default `8080`; `0` assigns an ephemeral port).
  - `:allow-non-loopback` — allow binding non-loopback addresses when `true`
    (default `false`, failing closed with `:serve/non-loopback-refused`).

  Returns a `citena.result` holding `{:host :port :url :server :stop! :await!}`."
  ([files-map]
   (start-server! files-map {}))
  ([files-map opts]
   (let [bind-host (if (contains? opts :bind) (:bind opts) default-bind)
         port (if (contains? opts :port) (:port opts) default-port)
         allow-non-loopback? (true? (:allow-non-loopback opts))]
     (result/let-ok [{:keys [host ^InetAddress address]} (validate-bind-address bind-host allow-non-loopback?)
                     valid-port (validate-port port)
                     route-table (build-route-table files-map)]
       (try
         (let [sock-addr (InetSocketAddress. address (int valid-port))
               ^HttpServer server (HttpServer/create sock-addr 0)
               ^ExecutorService executor (make-daemon-executor)
               stopped? (AtomicBoolean. false)
               latch (CountDownLatch. 1)
               stop-io! (fn []
                          (when (.compareAndSet stopped? false true)
                            (try
                              (.stop server 0)
                              (finally
                                (.shutdownNow executor))))
                          nil)
               stop! (fn []
                       (stop-io!)
                       (.countDown latch)
                       nil)
               await! (fn []
                        (.await latch)
                        nil)]
           (.createContext server "/" (make-handler route-table))
           (.setExecutor server executor)
           (.start server)
           (let [bound-port (.getPort (.getAddress server))
                 url (format-url host bound-port)]
             (result/ok {:host host
                         :port bound-port
                         :url url
                         :server server
                         :stop-io! stop-io!
                         :stop! stop!
                         :await! await!})))
         (catch IOException ex
           (result/err :serve/bind-failed
                       (str "Failed to start HTTP server on " host ":" valid-port
                            ": " (.getMessage ex)))))))))

(defn serve-blocking!
  "Starts the local read-only HTTP server, invokes optional `(:on-ready opts)`
  with `{:host :port :url}`, installs a JVM shutdown hook for clean
  `SIGINT`/`SIGTERM` teardown, and blocks until stopped.

  Returns a `citena.result` envelope."
  ([files-map]
   (serve-blocking! files-map {}))
  ([files-map opts]
   (result/map-ok
    (start-server! files-map opts)
    (fn [{:keys [host port url stop-io! stop! await!]}]
      (let [hook-running? (AtomicBoolean. false)
            hook (Thread. ^Runnable
                  (fn []
                    (.set hook-running? true)
                    (stop-io!))
                          "citena-http-shutdown")]
        (.addShutdownHook (Runtime/getRuntime) hook)
        (try
          (when-let [on-ready (:on-ready opts)]
            (on-ready {:host host :port port :url url}))
          (await!)
          {:host host :port port :url url}
          (catch InterruptedException _
            (.interrupt (Thread/currentThread))
            {:host host :port port :url url})
          (finally
            (when-not (.get hook-running?)
              (stop!)
              (try
                (.removeShutdownHook (Runtime/getRuntime) hook)
                (catch IllegalStateException _ nil))))))))))
