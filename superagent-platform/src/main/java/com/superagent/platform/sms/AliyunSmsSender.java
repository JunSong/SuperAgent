package com.superagent.platform.sms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.sms.SmsConfig;
import com.superagent.core.sms.SmsException;
import com.superagent.core.sms.SmsException.Reason;
import com.superagent.core.sms.SmsResult;
import com.superagent.core.sms.SmsSender;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Aliyun SMS (SendSms, RPC signature v1) over a plain HTTPS GET. One attempt, 10 seconds, no retry. The request URL
 * carries the AccessKey id and signature, so nothing about it goes into an error.
 */
public class AliyunSmsSender implements SmsSender {

    /** Fetches a URL and returns the body whatever the status; the seam tests replace. */
    public interface Transport {
        String get(URI uri) throws IOException, InterruptedException;
    }

    static final String ENDPOINT = "https://dysmsapi.aliyuncs.com/";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SmsConfig config;
    private final Transport transport;
    private final String endpoint;

    public AliyunSmsSender(SmsConfig config) {
        this(config, ENDPOINT, httpTransport());
    }

    public AliyunSmsSender(SmsConfig config, String endpoint, Transport transport) {
        this.config = config;
        this.endpoint = endpoint;
        this.transport = transport;
    }

    @Override
    public SmsResult send(String phone, String template, Map<String, String> variables) {
        String body;
        try {
            body = transport.get(URI.create(endpoint + "?" + signedQuery(phone, template, variables)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SmsException(Reason.NETWORK, "请求被中断");
        } catch (IOException e) {
            throw new SmsException(Reason.NETWORK, null);
        }
        try {
            JsonNode json = JSON.readTree(body);
            String code = json.path("Code").asText("");
            if ("OK".equals(code)) {
                return new SmsResult(json.path("BizId").asText(""));
            }
            throw map(code, json.path("Message").asText(""));
        } catch (IOException notJson) {
            throw new SmsException(Reason.UNKNOWN, "服务商返回了无法识别的内容");
        }
    }

    static SmsException map(String code, String message) {
        Reason reason;
        if (code.startsWith("InvalidAccessKeyId") || code.startsWith("SignatureDoesNotMatch") || code.equals("isv.ACCOUNT_NOT_EXISTS")
                || code.equals("Forbidden.RAM") || code.equals("MissingAccessKeyId")) {
            reason = Reason.CREDENTIAL;
        } else if (code.equals("isv.SMS_SIGNATURE_ILLEGAL") || code.equals("isv.SIGN_NAME_ILLEGAL")) {
            reason = Reason.SIGN_NOT_APPROVED;
        } else if (code.equals("isv.SMS_TEMPLATE_ILLEGAL") || code.equals("isv.TEMPLATE_MISSING_PARAMETERS")) {
            reason = Reason.TEMPLATE_NOT_APPROVED;
        } else if (code.equals("isv.MOBILE_NUMBER_ILLEGAL") || code.equals("isv.INVALID_PARAMETERS")) {
            reason = Reason.PHONE_FORMAT;
        } else if (code.startsWith("isv.BUSINESS_LIMIT_CONTROL") || code.equals("isv.DAY_LIMIT_CONTROL")
                || code.equals("isv.MOBILE_COUNT_OVER_LIMIT") || code.equals("Throttling.User")) {
            reason = Reason.RATE_LIMITED;
        } else if (code.equals("isv.AMOUNT_NOT_ENOUGH") || code.equals("isv.OUT_OF_SERVICE")) {
            reason = Reason.INSUFFICIENT_BALANCE;
        } else {
            reason = Reason.UNKNOWN;
        }
        return new SmsException(reason, reason == Reason.UNKNOWN ? code + " " + message : null);
    }

    private String signedQuery(String phone, String template, Map<String, String> variables) {
        TreeMap<String, String> p = new TreeMap<>();
        p.put("AccessKeyId", config.accessKeyId());
        p.put("Action", "SendSms");
        p.put("Format", "JSON");
        p.put("PhoneNumbers", phone.startsWith("+86") ? phone.substring(3) : phone);
        p.put("RegionId", "cn-hangzhou");
        p.put("SignName", config.signName());
        p.put("SignatureMethod", "HMAC-SHA1");
        p.put("SignatureNonce", UUID.randomUUID().toString());
        p.put("SignatureVersion", "1.0");
        p.put("TemplateCode", template);
        p.put("TemplateParam", paramJson(variables));
        p.put("Timestamp", Instant.now().toString().replaceAll("\\.\\d+Z$", "Z"));
        p.put("Version", "2017-05-25");
        StringBuilder canonical = new StringBuilder();
        p.forEach((k, v) -> canonical.append(canonical.length() == 0 ? "" : "&").append(encode(k)).append('=').append(encode(v)));
        String sign = hmac(config.accessKeySecret() + "&", "GET&" + encode("/") + "&" + encode(canonical.toString()));
        return "Signature=" + encode(sign) + "&" + canonical;
    }

    private static String paramJson(Map<String, String> variables) {
        try {
            return JSON.writeValueAsString(variables);
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }

    private static String hmac(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            return Base64.getEncoder().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Transport httpTransport() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return uri -> client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }
}
