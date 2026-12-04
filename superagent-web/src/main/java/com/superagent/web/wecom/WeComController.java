package com.superagent.web.wecom;

import com.superagent.core.error.ForbiddenException;
import com.superagent.event.wecom.WeComConnector;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The company WeCom app's callback. One path per company (the app's URL is pasted into that company's WeCom admin),
 * open to the internet but refused unless the signature matches that company's callback token and the ciphertext
 * carries its corp id. WeCom retries a callback it doesn't get an answer to within five seconds, so a message is
 * acknowledged before it is processed.
 */
@RestController
@RequestMapping("/api/v1/wecom")
public class WeComController {

    private final WeComConnector wecom;

    public WeComController(WeComConnector wecom) {
        this.wecom = wecom;
    }

    @GetMapping(value = "/callback/{company}", produces = MediaType.TEXT_PLAIN_VALUE)
    public String verify(@PathVariable String company,
                         @RequestParam(value = "msg_signature", required = false) String signature,
                         @RequestParam(required = false) String timestamp,
                         @RequestParam(required = false) String nonce,
                         @RequestParam(required = false) String echostr) {
        String plain = wecom.verify(company, signature, timestamp, nonce, echostr);
        if (plain == null) {
            throw new ForbiddenException("企业微信回调校验失败");
        }
        return plain;
    }

    @PostMapping(value = "/callback/{company}", produces = MediaType.TEXT_PLAIN_VALUE)
    public String receive(@PathVariable String company,
                          @RequestParam(value = "msg_signature", required = false) String signature,
                          @RequestParam(required = false) String timestamp,
                          @RequestParam(required = false) String nonce,
                          @RequestBody(required = false) String body) {
        return wecom.receive(company, signature, timestamp, nonce, body);
    }
}
