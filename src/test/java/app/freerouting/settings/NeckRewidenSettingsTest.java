package app.freerouting.settings;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.settings.sources.CliSettings;
import app.freerouting.settings.sources.DefaultSettings;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** CLI plumbing, defaults and parsing of router.autorouter.neck_rewiden and neck_steps. */
class NeckRewidenSettingsTest {

  @Test
  void cliFlagsReachRouterSettings() {
    CliSettings cli =
        new CliSettings(
            new String[] {
              "--router.autorouter.neck_rewiden=true", "--router.autorouter.neck_steps=0.75,0.5"
            });
    RouterSettings settings = cli.getSettings();
    assertTrue(settings.isNeckRewiden());
    assertArrayEquals(new double[] {0.75, 0.5}, settings.getNeckStepFractions(), 1e-12);
  }

  @Test
  void defaultsAreOff() {
    RouterSettings defaults = new SettingsMerger(new DefaultSettings()).merge();
    assertFalse(defaults.isNeckRewiden());
    assertEquals(0, defaults.getNeckStepFractions().length);
    assertFalse(new RouterSettings().isNeckRewiden());
    assertEquals(0, new RouterSettings().getNeckStepFractions().length);
  }

  @Test
  void cloneCarriesTheFields() {
    RouterSettings settings = new RouterSettings();
    settings.autorouter.neckRewiden = true;
    settings.autorouter.neckSteps = "0.5";
    RouterSettings copy = settings.clone();
    assertTrue(copy.isNeckRewiden());
    assertArrayEquals(new double[] {0.5}, copy.getNeckStepFractions(), 1e-12);
  }

  @Test
  void invalidStepsAreSkippedAndReported() {
    List<String> invalid = new ArrayList<>();
    double[] steps = RouterSettings.parseNeckSteps(" 0.5, ,abc,1.0,0,-0.2,0.5,0.25 ", invalid);
    assertArrayEquals(new double[] {0.5, 0.25}, steps, 1e-12);
    assertEquals(List.of("abc", "1.0", "0", "-0.2"), invalid);

    RouterSettings settings = new RouterSettings();
    settings.autorouter.neckSteps = "0.5,2";
    settings.validate();
    assertTrue(
        settings.validationWarnings.stream().anyMatch(w -> w.contains("neck_steps entry '2'")));
  }
}
