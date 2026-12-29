package com.ainvr.input;

import com.ainvr.hub.MissOpener;
import com.ainvr.model.CameraDevice;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public final class ExternalInputs {
    private static final String PREFIX = "ext-";
    private final Map<String, Input> inputs = new LinkedHashMap<>();
    private final List<CameraDevice> devices;

    public ExternalInputs(Environment environment) {
        var configured = Binder.get(environment).bind("ainvr.inputs", Bindable.listOf(Input.class)).orElse(List.of());
        for (Input input : configured) {
            if (input.id() == null || !input.id().matches("[A-Za-z0-9_-]{1,48}")) {
                throw new IllegalArgumentException("ainvr.inputs 的 id 需为 1–48 位字母、数字、下划线或中划线");
            }
            if (inputs.putIfAbsent(PREFIX + input.id(), input) != null) {
                throw new IllegalArgumentException("ainvr.inputs 中的 id 重复：" + input.id());
            }
        }
        devices = inputs.values().stream().map(Input::device).toList();
    }

    public static boolean isExternal(String did) {
        return did != null && did.startsWith(PREFIX);
    }

    public List<CameraDevice> devices() {
        return devices;
    }

    public MissOpener openerFor(CameraDevice device) {
        Input input = inputs.get(device.did());
        if (input == null) {
            throw new IllegalArgumentException("未配置该外部摄像头");
        }
        return () -> {
            URI endpoint = input.endpoint();
            URI stream = input.direct() ? endpoint : OnvifMedia.resolve(endpoint, input);
            return RtspSession.open(input.authorizedUrl(stream));
        };
    }

    record Input(String id, String name, String url, String username, String password, String profile) {
        URI endpoint() {
            URI endpoint = parseUrl(url);
            if (!Set.of("rtsp", "http", "https").contains(endpoint.getScheme())) {
                throw new IllegalArgumentException("ainvr.inputs 的 url 仅支持 rtsp、http 或 https");
            }
            if (password != null && !password.isEmpty() && (username == null || username.isBlank())) {
                throw new IllegalArgumentException("ainvr.inputs 已设密码，需同时设置用户名");
            }
            return endpoint;
        }

        boolean direct() {
            return url.trim().startsWith("rtsp:");
        }

        CameraDevice device() {
            String label = name == null || name.isBlank() ? id : name.trim();
            String host = endpoint().getHost();
            return new CameraDevice(PREFIX + id, label, direct() ? "RTSP" : "ONVIF", "", host, true);
        }

        String authorizedUrl(URI stream) {
            if (username == null || username.isBlank()) {
                return stream.toASCIIString();
            }
            String credentials = encode(username) + ":" + encode(password == null ? "" : password);
            return "rtsp://" + credentials + "@" + stream.toASCIIString().substring("rtsp://".length());
        }

        private static String encode(String value) {
            return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
        }

        @Override
        public String toString() {
            return "Input[" + id + "]";
        }
    }

    static URI parseUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value == null ? "" : value.trim());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("外部摄像头地址格式错误");
        }
        if (uri.getScheme() == null || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("外部摄像头地址必须包含主机，不能内嵌凭据或片段");
        }
        return uri;
    }
}
