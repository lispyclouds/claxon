(ns claxon.client
  (:require
   [claxon.conf :as conf]
   [claxon.impl.common :as ic]
   [claxon.impl.read :as ir]
   [claxon.impl.sock :as sock]
   [claxon.impl.write :as iw])
  (:import
   [java.io BufferedInputStream BufferedOutputStream]
   [java.net InetSocketAddress Socket]
   [java.util.concurrent ExecutorService Executors]
   [java.util.concurrent.locks ReentrantLock]))

(defn add-handler
  "Registers handler to be called on conn whenever an incoming frame matches op and args.
  As part of args, subjects work as patterns as defined by NATS subject hierarchy wildcards.
  Takes in an optional error-handler in case of uncaught exceptions in the handler.
  The handler will be passed in the frame and conn, the err-handler the exception as well.
  Each matching handler invocation is submitted to the connection's executor, so handlers
  may run concurrently and out of order across frames and across handlers; handlers must
  be thread-safe or provide their own ordering.
  NOTE: Uncaught exceptions in the error-handler will be swallowed.
  Returns a handler id, usable with remove-handler."
  ([conn handler matches]
   (add-handler conn handler nil matches))
  ([{:keys [handlers handler-ids]} handler err-handler {:keys [op args]}]
   (let [id (swap! handler-ids inc)]
     (swap! handlers
            assoc-in
            [op id]
            {:fn handler
             :efn err-handler
             :matches {:args args}})
     id)))

(defn remove-handler
  "Unregisters the handler in a conn by id."
  [{:keys [handlers]} id]
  (swap! handlers update-vals #(dissoc % id)) ;; Tradeoff: number of ops should be quite low
  nil)

(defn connect
  "Connects to a NATS server and performs the INFO/CONNECT handshake, upgrading to TLS if required.
  opts are merged over claxon.conf/defaults.
  Credentials found in the URLs are preferred over the ones supplied as fn opts.
  Throws if multiple authentication mechanisms (user/pass and token) are configured.
  Returns a conn map to be passed to other functions."
  ([]
   (connect {}))
  ([opts]
   (let [opts (merge (conf/defaults) opts)
         {:keys [claxon/urls
                 claxon/timeout-ms
                 claxon/executor
                 claxon/handlers
                 claxon/verify-tls
                 claxon/ssl-context
                 claxon/ca-certs
                 claxon/frame-shapes]} opts
         url-opts (->> urls
                       (map ic/parse-nats-url)
                       (shuffle)
                       (map (fn [url-info]
                              (assoc url-info :opts (ic/merge-credentials opts url-info)))))
         {:keys [host port ^Socket socket]
          selected-opts :opts}
         (some (fn [{:keys [^String host ^Integer port] :as url-info}]
                 (try
                   (assoc url-info
                          :socket (doto (Socket.)
                                    (.connect (InetSocketAddress. host port) timeout-ms)))
                   (catch Exception _ false)))
               url-opts)
         _ (when-not socket
             (throw (ex-info "Cannot connect to any of the urls" {:urls urls})))
         in (-> socket
                .getInputStream
                BufferedInputStream.)
         out (-> socket
                 .getOutputStream
                 BufferedOutputStream.)
         conn {:socket socket
               :in in
               :out out
               :frame-shapes frame-shapes
               :write-lock (ReentrantLock.)
               :handler-ids (atom 0)
               :handlers (atom {})} ;; TODO: indexed on op -> hid -> handler, ENHANCE moar
         info (-> in
                  (ir/read-frame frame-shapes)
                  :args
                  :info)
         conn (if (get info "tls_required")
                (let [ssock (sock/->tls {:socket socket
                                         :host host
                                         :port port
                                         :verify verify-tls
                                         :ca-certs ca-certs
                                         :ssl-context ssl-context})]
                  (assoc conn
                         :socket ssock
                         :in (-> ssock
                                 .getInputStream
                                 BufferedInputStream.)
                         :out (-> ssock
                                  .getOutputStream
                                  BufferedOutputStream.)))
                conn)
         owns-executor? (nil? executor)
         executor (or executor (Executors/newVirtualThreadPerTaskExecutor))
         conn (assoc conn :executor executor)]
     (try
       (run! (fn [[{:keys [op args]} {:keys [f ef]}]]
               (add-handler conn f ef {:op op :args args}))
             handlers)
       (ir/start conn)
       (iw/snd conn
               "CONNECT"
               {:opts (dissoc selected-opts
                              :claxon/urls
                              :claxon/timeout-ms
                              :claxon/executor
                              :claxon/handlers
                              :claxon/verify-tls
                              :claxon/ssl-context
                              :claxon/ca-certs
                              :claxon/frame-shapes)}
               nil)
       conn
       (catch Throwable t
         (when owns-executor?
           (ExecutorService/.shutdown executor))
         (Socket/.close (:socket conn))
         (throw t))))))

(defn invoke
  "Sends a frame ({:op ... :args ... :payloads ...}) to the server over conn.
  op: the operation, eg PUB, SUB, PING etc as a string
  args: the map of args, eg {:subject foo :sid 10}
  payloads: the map of (generally bytes payloads), eg for PUB"
  [conn {:keys [op args payloads]}]
  (iw/snd conn op args payloads))

(defn close
  "Closes conn by cleaning up all underlying resources."
  [{:keys [socket executor]}]
  (ExecutorService/.shutdown executor)
  (Socket/.close socket))

(comment
  (set! *warn-on-reflection* true)

  (def conn (connect {:claxon/ca-certs ["/home/lispyclouds/Downloads/certs/ca-cert.pem"]}))

  (invoke conn {:op "PING"})

  (close conn))
