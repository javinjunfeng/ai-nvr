package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.PresenceSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PresenceWebTest {
    private static final String PATH = "/api/settings/presence";
    private static final String VALID = """
            {"stationaryEnabled":true,"loiteringEnabled":false,"stationarySec":15,
             "loiteringSec":120,"sampleSec":5,"dids":["d1","d1"]}
            """;

    private MockMvc mvc(AppSettingsStore settings) {
        SettingsController controller = new SettingsController(null, null, null, settings, null, null,
                new ObjectMapper(), null, null, null, null, null, null, null, null);
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void disabledByDefaultAndRoundTripsAcrossRestartsAndBackups(@TempDir Path dir) throws Exception {
        AppSettingsStore settings = new AppSettingsStore(dir);
        MockMvc web = mvc(settings);
        web.perform(get(PATH)).andExpect(status().isOk())
                .andExpect(jsonPath("$.stationaryEnabled").value(false))
                .andExpect(jsonPath("$.loiteringEnabled").value(false))
                .andExpect(jsonPath("$.dids").isEmpty());
        web.perform(put(PATH).contentType("application/json").content(VALID)).andExpect(status().isOk())
                .andExpect(jsonPath("$.stationarySec").value(15)).andExpect(jsonPath("$.dids.length()").value(1));
        PresenceSettings expected = new PresenceSettings(true, false, 15, 120, 5, List.of("d1"));
        assertEquals(expected, new AppSettingsStore(dir).presenceSettings());
        AppSettingsStore restored = new AppSettingsStore(dir.resolve("restored"));
        restored.importAll(settings.all());
        assertEquals(expected, restored.presenceSettings());
    }

    @Test
    void rejectsInvalidIntervalsThresholdsAndDeviceListsWithoutEnablingAll(@TempDir Path dir) throws Exception {
        AppSettingsStore settings = new AppSettingsStore(dir);
        MockMvc web = mvc(settings);
        for (String invalid : List.of("{}", VALID.replace(":5,", ":1,"), VALID.replace(":5,", ":8,"),
                VALID.replace(":15,", ":10.7,"), VALID.replace(":120,", ":86401,"), VALID.replace("d1", " "))) {
            web.perform(put(PATH).contentType("application/json").content(invalid)).andExpect(status().isBadRequest());
        }
        assertEquals(PresenceSettings.DEFAULTS, settings.presenceSettings());
    }
}
