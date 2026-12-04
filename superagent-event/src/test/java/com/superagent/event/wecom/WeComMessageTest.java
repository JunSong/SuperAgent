package com.superagent.event.wecom;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WeComMessageTest {

    @Test
    void readsTheFieldsAnAppCallbackCarries() {
        WeComMessage m = WeComMessage.parse("""
                <xml>
                  <ToUserName><![CDATA[wx5823bf96d3bd56c7]]></ToUserName>
                  <FromUserName><![CDATA[zhangsan]]></FromUserName>
                  <CreateTime>1348831860</CreateTime>
                  <MsgType><![CDATA[text]]></MsgType>
                  <Content><![CDATA[今天进度怎么样]]></Content>
                  <MsgId>1234567890123456</MsgId>
                  <AgentID>1000002</AgentID>
                </xml>
                """);
        assertThat(m.fromUser()).isEqualTo("zhangsan");
        assertThat(m.msgType()).isEqualTo(WeComMessage.TEXT);
        assertThat(m.content()).isEqualTo("今天进度怎么样");
        assertThat(m.msgId()).isEqualTo("1234567890123456");
        assertThat(m.agentId()).isEqualTo("1000002");
        assertThat(m.createTime()).isEqualTo(1348831860L);
        assertThat(m.chatId()).isNull(); // a one-to-one chat
    }

    @Test
    void theOuterEnvelopeOnlyHoldsTheCiphertext() {
        assertThat(WeComMessage.encryptOf("<xml><ToUserName>corp</ToUserName><Encrypt><![CDATA[abc==]]></Encrypt></xml>"))
                .isEqualTo("abc==");
    }

    @Test
    void whatIsNotXmlAndWhatCarriesADoctypeAreRefused() {
        assertThat(WeComMessage.encryptOf("not xml")).isNull();
        assertThat(WeComMessage.parse("<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>"
                + "<xml><Content>&e;</Content></xml>")).isNull();
    }
}
