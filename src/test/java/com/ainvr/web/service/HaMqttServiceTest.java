package com.ainvr.web.service;

import com.ainvr.model.CameraDevice;
import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HaMqttServiceTest {
    @Test
    void presenceSensorsHaveDiscoveryAndIndependentStateTopics(@TempDir Path directory) throws Exception {
        var settings = new AppSettingsStore(directory);
        var events = new EventStore(directory);
        var catalog = mock(DeviceCatalog.class);
        when(catalog.all()).thenReturn(List.of(new CameraDevice("front", "门口", "cam", "", "", true)));
        var client = mock(MqttClient.class);
        when(client.isConnected()).thenReturn(true);
        var service = new HaMqttService(settings, events, catalog, mock(LiveFrameService.class));
        service.init();
        try {
            ReflectionTestUtils.setField(service, "client", client);
            ReflectionTestUtils.setField(service, "activeCfg", settings.mqtt());
            ReflectionTestUtils.setField(service, "connected", true);
            ReflectionTestUtils.invokeMethod(service, "publishAll", settings.mqtt());
            for (String type : List.of("stationary", "loitering")) {
                String topic = "ainvr/cam/front/" + type;
                verify(client).publish(eq("homeassistant/binary_sensor/ainvr_front_" + type + "/config"),
                        argThat(message -> message.toString().contains(topic)));
                verify(client).publish(eq(topic), argThat(message -> "OFF".equals(message.toString())));
                events.add("front", "门口", type, "warning", "测试", 0.8, null, List.of());
                verify(client).publish(eq(topic), argThat(message -> "ON".equals(message.toString())));
            }
        } finally {
            service.shutdown();
        }
    }
}
