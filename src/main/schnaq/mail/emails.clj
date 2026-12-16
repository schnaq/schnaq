(ns schnaq.mail.emails
  "Handle sending emails to users."
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [com.fulcrologic.guardrails.core :refer [>defn >defn- ?]]
            [hiccup.util :as hiccup-util]
            [postal.core :refer [send-message]]
            [schnaq.config :as config]
            [schnaq.database.specs :as specs]
            [schnaq.links :as schnaq-links]
            [schnaq.mail.template :as template]
            [schnaq.sentry :as sentry]
            [taoensso.timbre :as log])
  (:import (com.sun.mail.smtp SMTPAddressFailedException SMTPSendFailedException SMTPSenderFailedException)
           (com.sun.mail.util MailConnectException)
           (java.io IOException)))

(def ^:private email-config->env-var
  {:sender-address "EMAIL_SENDER_ADDRESS"
   :sender-host "EMAIL_HOST"
   :sender-username "EMAIL_USERNAME"
   :sender-password "EMAIL_PASSWORD"})

(defn- email-value-missing?
  [v]
  (or (nil? v) (and (string? v) (empty? v))))

(defn missing-email-config-keys
  "Return env var names for unset email configuration values."
  []
  (->> email-config->env-var
       (keep (fn [[config-key env-var]]
               (when (email-value-missing? (get config/email config-key))
                 env-var)))
       vec))

(defn mail-configured?
  "True when all required email configuration values are set."
  []
  (empty? (missing-email-config-keys)))

(def ^:private conn {:host (:sender-host config/email)
                     :port (:sender-port config/email)
                     :ssl true
                     :user (:sender-username config/email)
                     :pass (:sender-password config/email)
                     ;; javax.mail waits forever by default. Values must be
                     ;; strings, other number types are silently ignored.
                     :connectiontimeout "10000"
                     :timeout "30000"
                     :writetimeout "30000"})

(def ^:private max-send-attempts 3)

(def ^:private retry-backoff-ms
  "Pause before the n-th retry."
  [2000 5000])

(def ^:private missing-config-logged? (atom false))

(defn- log-missing-email-config-once!
  []
  (when (compare-and-set! missing-config-logged? false true)
    (log/warn "E-Mail not configured. Missing environment variables:"
              (str/join ", " (missing-email-config-keys)))))

(>defn- valid-mail
  "Check valid mail"
  [mail]
  [string? :ret (? string?)]
  (if (re-matches #"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,10}" mail)
    mail
    (log/info (format "Mail validation failed for address %s" mail))))

(def ^:private failed-sendings (atom '()))

(defn- report-failed-sending!
  [recipient exception]
  (sentry/capture-exception! exception
                             {:tags {:mail-recipient-domain (second (str/split recipient #"@"))}})
  (swap! failed-sendings conj recipient))

(defn- postal-send-success?
  [result]
  (zero? (:code result 99)))

(defn- smtp-return-code
  "Return code of an SMTP rejection, -1 if the server closed the connection."
  [exception]
  (condp instance? exception
    SMTPSendFailedException (.getReturnCode ^SMTPSendFailedException exception)
    SMTPAddressFailedException (.getReturnCode ^SMTPAddressFailedException exception)
    SMTPSenderFailedException (.getReturnCode ^SMTPSenderFailedException exception)
    nil))

(defn- transient-error?
  [exception]
  (let [code (smtp-return-code exception)]
    (or (instance? MailConnectException exception)
        (instance? IOException exception)
        (and code (or (neg? code) (<= 400 code 499))))))

(defn transient-mail-failure?
  "True if sending may succeed when tried again: dropped or timed out
  connections (e.g. `[EOF]`) and temporary `4xx` rejections. Permanent errors
  like `5xx` or failed authentication are not retried."
  [exception]
  (boolean (some transient-error? (take-while some? (iterate ex-cause exception)))))

(defn send-with-retry
  "Call `send-fn` up to `max-send-attempts` times as long as it throws a
  transient mail failure. Rethrows the last exception otherwise."
  ([send-fn] (send-with-retry send-fn #(Thread/sleep (long %))))
  ([send-fn sleep-fn]
   (loop [attempt 1]
     (let [outcome (try
                     {:result (send-fn)}
                     (catch Exception e
                       (if (and (< attempt max-send-attempts) (transient-mail-failure? e))
                         {:retry e}
                         (throw e))))]
       (if-let [e (:retry outcome)]
         (do
           (log/warn (format "Sending mail failed transiently (attempt %d/%d): %s"
                             attempt max-send-attempts (ex-message e)))
           (sleep-fn (get retry-backoff-ms (dec attempt) (peek retry-backoff-ms)))
           (recur (inc attempt)))
         (:result outcome))))))

(>defn- send-mail-with-custom-body
  "Sends a single mail to a recipient with a passed body."
  [title recipient body]
  [string? string? coll? :ret (? coll?)]
  (if (mail-configured?)
    (if (valid-mail recipient)
      (try
        (let [result (send-with-retry
                      #(send-message conn {:from (:sender-address config/email)
                                           :to recipient
                                           :subject title
                                           :body body}))]
          (if (postal-send-success? result)
            (do
              (log/info "Sent mail to" recipient)
              (Thread/sleep 100))
            (do
              (log/error "Failed to send mail to" recipient "postal returned" result)
              (report-failed-sending! recipient (ex-info (str "Mail sending failed: " (pr-str result)) {:postal-result result})))))
        (catch Exception exception
          (log/error "Failed to send mail to" recipient)
          (log/error exception)
          (report-failed-sending! recipient exception)))
      (swap! failed-sendings conj recipient))
    (do
      (log-missing-email-config-once!)
      (log/info (format "Should send an email to %s now, but email is not configured." recipient)))))

(>defn send-mail
  "Sends a single mail to the recipient. Title and content are used as passed."
  ([title content recipient]
   [string? string? string? :ret (? coll?)]
   (send-mail-with-custom-body title recipient (template/mail "" title "" content "" "")))
  ([mail-title header title content recipient]
   [string? string? string? string? string? :ret (? coll?)]
   (send-mail-with-custom-body mail-title recipient (template/mail header title "" content "" "")))
  ([mail-title header title sub-title content additional-html-content additional-plain-content recipient]
   [string? string? string? string? string? string? string? string? :ret (? coll?)]
   (send-mail-with-custom-body mail-title recipient
                               (template/mail header
                                              title
                                              sub-title
                                              content
                                              additional-html-content
                                              additional-plain-content))))

(>defn send-mails
  "Sends an email with a `title` and `content` to all valid recipients.
  Returns a list of invalid addresses and failed sends."
  [title content recipients]
  [string? string? (s/coll-of string?) :ret any?]
  (reset! failed-sendings '())
  (run! (partial send-mail title content) recipients)
  {:failed-sendings @failed-sendings})

(>defn send-flagged-post
  "Send a mail containing the content and link to the flagged statement "
  [discussion statement recipients]
  [::specs/discussion ::specs/statement (s/coll-of string?) :ret any?]
  (send-mails
   "[Aktion erforderlich] Beitrag mit bedenklichem Inhalt!"
   (format "Diese Mail erhalten die schnaq Administrator:innen und der:die Autor:in des schnaqs.\n\nEin:e Nutzer:in hat folgenden Beitrag als Bedenklich gemeldet:\n\n\"%s\"\n\n %s"
           (hiccup-util/escape-html (:statement/content statement))
           (schnaq-links/get-link-to-statement
            (:discussion/share-hash discussion)
            (:db/id statement)))
   recipients))
