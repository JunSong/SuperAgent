package com.superagent.event.wecom;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

/** One decrypted WeCom callback message (or event), as the XML WeCom sends. */
record WeComMessage(String toUser, String fromUser, long createTime, String msgType, String content, String msgId,
                    String agentId, String chatId, String event, String eventKey) {

    static final String TEXT = "text";
    static final String EVENT = "event";

    /** The outer envelope's {@code <Encrypt>}, before anything is decrypted. */
    static String encryptOf(String xml) {
        Element root = root(xml);
        return root == null ? null : text(root, "Encrypt");
    }

    static WeComMessage parse(String xml) {
        Element root = root(xml);
        if (root == null) {
            return null;
        }
        return new WeComMessage(text(root, "ToUserName"), text(root, "FromUserName"), number(text(root, "CreateTime")),
                text(root, "MsgType"), text(root, "Content"), text(root, "MsgId"), text(root, "AgentID"),
                text(root, "ChatId"), text(root, "Event"), text(root, "EventKey"));
    }

    /** Null when it isn't XML at all. External entities are refused: this comes from outside. */
    private static Element root(String xml) {
        if (xml == null || xml.isBlank()) {
            return null;
        }
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setExpandEntityReferences(false);
            Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
            return doc.getDocumentElement();
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(Element root, String tag) {
        NodeList nodes = root.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent();
    }

    private static long number(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
