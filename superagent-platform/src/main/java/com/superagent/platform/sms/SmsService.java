package com.superagent.platform.sms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.core.connector.ConnectorCredential;
import com.superagent.core.connector.ConnectorCredentialStore;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.sms.SmsConfig;
import com.superagent.core.sms.SmsException;
import com.superagent.core.sms.SmsException.Reason;
import com.superagent.core.sms.SmsResult;
import com.superagent.core.sms.SmsSender;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** The current company's SMS sender: its account is kept encrypted, per company, next to the connector secrets. */
@Service
public class SmsService implements SmsSender {

    static final String CONNECTOR_ID = "sms";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ConnectorCredentialStore credentials;
    private final SecretCipher cipher;
    private final Function<SmsConfig, SmsSender> provider;

    @org.springframework.beans.factory.annotation.Autowired
    public SmsService(ConnectorCredentialStore credentials, SecretCipher cipher) {
        this(credentials, cipher, AliyunSmsSender::new);
    }

    SmsService(ConnectorCredentialStore credentials, SecretCipher cipher, Function<SmsConfig, SmsSender> provider) {
        this.credentials = credentials;
        this.cipher = cipher;
        this.provider = provider;
    }

    public void save(SmsConfig config) {
        try {
            credentials.save(new ConnectorCredential(CONNECTOR_ID, ConnectorCredential.COMPANY,
                    cipher.encrypt(JSON.writeValueAsString(config)), config.signName(), Instant.now()));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public Optional<SmsConfig> config() {
        return credentials.find(CONNECTOR_ID, ConnectorCredential.COMPANY).map(c -> {
            try {
                return JSON.readValue(cipher.decrypt(c.secretCipher()), SmsConfig.class);
            } catch (IOException e) {
                throw new IllegalStateException("The stored SMS configuration cannot be read");
            }
        });
    }

    @Override
    public SmsResult send(String phone, String template, Map<String, String> variables) {
        SmsConfig config = config().orElseThrow(() -> new SmsException(Reason.NOT_CONFIGURED, null));
        String code = LOGIN_CODE.equals(template) ? config.loginTemplateCode() : template;
        return provider.apply(config).send(phone, code, variables);
    }
}
