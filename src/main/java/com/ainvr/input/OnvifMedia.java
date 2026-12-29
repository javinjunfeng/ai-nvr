package com.ainvr.input;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

final class OnvifMedia {
    private static final String MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    private static final String SECURITY = "http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-";
    private static final int MAX_BYTES = 1_048_576;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(5, TimeUnit.SECONDS).build();

    private OnvifMedia() {
    }

    static URI resolve(URI endpoint, ExternalInputs.Input input) throws IOException {
        String profile = input.profile();
        if (profile == null || profile.isBlank()) {
            Element profiles = call(endpoint, input, "GetProfiles", "", "Profiles");
            profile = profiles.getAttribute("token");
            if (profile.isBlank()) {
                throw new IOException("ONVIF 未返回媒体配置");
            }
        }
        String params = "<trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>"
                + "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup>"
                + "<trt:ProfileToken>" + escape(profile) + "</trt:ProfileToken>";
        String value = call(endpoint, input, "GetStreamUri", params, "Uri").getTextContent();
        URI stream = ExternalInputs.parseUrl(value);
        if (!"rtsp".equals(stream.getScheme()) || !endpoint.getHost().equalsIgnoreCase(stream.getHost())) {
            throw new IOException("ONVIF 需返回同主机 RTSP 地址");
        }
        return stream;
    }

    private static Element call(URI endpoint, ExternalInputs.Input input, String method,
                                String params, String element) throws IOException {
        String body = "<s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:trt=\"" + MEDIA
                + "\" xmlns:tt=\"http://www.onvif.org/ver10/schema\">" + security(input)
                + "<s:Body><trt:" + method + ">" + params + "</trt:" + method + "></s:Body></s:Envelope>";
        MediaType type = MediaType.get("application/soap+xml; charset=utf-8; action=\"" + MEDIA + "/" + method + "\"");
        Request request = new Request.Builder().url(endpoint.toASCIIString())
                .post(RequestBody.create(body, type)).build();
        byte[] response;
        try (Response result = HTTP.newCall(request).execute()) {
            if (!result.isSuccessful() || result.body() == null) {
                throw new IOException("ONVIF " + method + " 返回 HTTP " + result.code());
            }
            response = result.body().byteStream().readNBytes(MAX_BYTES + 1);
        }
        if (response.length > MAX_BYTES) {
            throw new IOException("ONVIF 响应过大");
        }
        try {
            var factory = DocumentBuilderFactory.newDefaultNSInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            var document = parser.parse(new ByteArrayInputStream(response));
            var result = document.getElementsByTagNameNS("*", element).item(0);
            if (result instanceof Element found) {
                return found;
            }
        } catch (ParserConfigurationException | SAXException error) {
            throw new IOException("ONVIF SOAP 响应无效");
        }
        throw new IOException("ONVIF " + method + " 缺少 " + element);
    }

    private static String security(ExternalInputs.Input input) {
        if (input.username() == null || input.username().isBlank()) {
            return "";
        }
        byte[] nonce = new byte[20];
        RANDOM.nextBytes(nonce);
        String created = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        String password = input.password() == null ? "" : input.password();
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
        digest.update(nonce);
        digest.update(created.getBytes(UTF_8));
        String encoded = Base64.getEncoder().encodeToString(digest.digest(password.getBytes(UTF_8)));
        return "<s:Header><wsse:Security s:mustUnderstand=\"1\" xmlns:wsse=\"" + SECURITY
                + "wssecurity-secext-1.0.xsd\" xmlns:wsu=\"" + SECURITY + "wssecurity-utility-1.0.xsd\">"
                + "<wsse:UsernameToken><wsse:Username>" + escape(input.username()) + "</wsse:Username>"
                + "<wsse:Password Type=\"" + SECURITY + "username-token-profile-1.0#PasswordDigest\">"
                + encoded + "</wsse:Password><wsse:Nonce EncodingType=\"" + SECURITY
                + "soap-message-security-1.0#Base64Binary\">" + Base64.getEncoder().encodeToString(nonce)
                + "</wsse:Nonce><wsu:Created>" + created + "</wsu:Created>"
                + "</wsse:UsernameToken></wsse:Security></s:Header>";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
