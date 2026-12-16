(ns schnaq.mail.emails-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [schnaq.mail.emails :as emails])
  (:import (com.sun.mail.smtp SMTPSendFailedException)
           (java.net SocketTimeoutException)
           (java.util Properties)
           (javax.mail AuthenticationFailedException MessagingException Provider Session)))

(deftest single-mail-implementation-test
  (testing "Only postal's javax.mail implementation is on the classpath."
    (is (nil? (io/resource "META-INF/services/jakarta.mail.Provider")))
    (is (.isAssignableFrom Provider (Class/forName "com.sun.mail.imap.IMAPProvider")))
    (is (some? (.getProvider (Session/getInstance (Properties.)) "smtp")))))

(defn- smtp-send-failed [code message]
  (SMTPSendFailedException. "DATA" code message nil nil nil nil))

(deftest transient-mail-failure?-test
  (testing "Dropped connections and temporary rejections are transient."
    (is (emails/transient-mail-failure? (smtp-send-failed -1 "[EOF]")))
    (is (emails/transient-mail-failure? (smtp-send-failed 421 "421 Service not available")))
    (is (emails/transient-mail-failure? (MessagingException. "wrapped" (SocketTimeoutException. "Read timed out")))))
  (testing "Permanent errors are not retried."
    (is (not (emails/transient-mail-failure? (smtp-send-failed 554 "554 Rejected"))))
    (is (not (emails/transient-mail-failure? (AuthenticationFailedException. "535 Authentication failed"))))
    (is (not (emails/transient-mail-failure? (ex-info "boom" {}))))))

(deftest send-with-retry-test
  (let [no-sleep (fn [_])]
    (testing "Succeeds after transient failures."
      (let [calls (atom 0)
            send-fn #(if (< (swap! calls inc) 3)
                       (throw (smtp-send-failed -1 "[EOF]"))
                       {:code 0})]
        (is (= {:code 0} (emails/send-with-retry send-fn no-sleep)))
        (is (= 3 @calls))))
    (testing "Gives up after three attempts and rethrows the original exception."
      (let [calls (atom 0)
            failure (smtp-send-failed -1 "[EOF]")]
        (is (thrown-with-msg? SMTPSendFailedException #"EOF"
                              (emails/send-with-retry #(do (swap! calls inc) (throw failure)) no-sleep)))
        (is (= 3 @calls))))
    (testing "Permanent failures are not retried."
      (let [calls (atom 0)]
        (is (thrown? AuthenticationFailedException
                     (emails/send-with-retry #(do (swap! calls inc)
                                                  (throw (AuthenticationFailedException. "535")))
                                             no-sleep)))
        (is (= 1 @calls))))))
