import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  addDefaultSetting,
  assertEditablePayload,
  COMMANDS,
  changeCommand,
  changeDataField,
  changeSetting,
  changeTopLevelField,
  createRemotePayload,
  parseRemotePayload,
  splitTargets,
  stringifyPayload,
  validateRemotePayload,
} from "#/components/remote-control/payload";
import { SETTINGS_CATALOG } from "#/components/remote-control/settings-catalog";

describe("shared remote message editor", () => {
  it("builds the same command/settings payloads for MQTT and UnifiedPush except for type", () => {
    for (const kind of ["command", "settings"] as const) {
      const mqtt = createRemotePayload("mqtt", kind);
      const unifiedPush = createRemotePayload("unifiedpush", kind);
      expect(unifiedPush).toEqual({ type: kind, ...mqtt });
      expect(
        validateRemotePayload(
          stringifyPayload(unifiedPush),
          "unifiedpush",
          kind,
        ),
      ).toBe(JSON.stringify(unifiedPush));
      expect(validateRemotePayload(stringifyPayload(mqtt), "mqtt", kind)).toBe(
        JSON.stringify(mqtt),
      );
    }
  });

  it("exposes all documented commands with valid type-specific defaults", () => {
    const documented = readFileSync(
      new URL(
        "../../../content/docs/settings/mqtt/topics/command.mdx",
        import.meta.url,
      ),
      "utf8",
    );
    for (const definition of COMMANDS) {
      expect(documented).toContain(`"command": "${definition.name}"`);
      const message = createRemotePayload(
        "unifiedpush",
        "command",
        definition.name,
      );
      expect(message.command).toBe(definition.name);
      if (definition.name === "toast")
        expect(message.data).toEqual({ message: "Hello from Webview Kiosk!" });
    }
    expect(COMMANDS).toHaveLength(18);
  });

  it("validates default command payloads for MQTT and UnifiedPush", () => {
    for (const transport of ["mqtt", "unifiedpush"] as const) {
      for (const definition of COMMANDS) {
        const missingDefault = (definition.fields ?? []).some(
          (field) =>
            field.required && definition.defaults?.[field.key] === undefined,
        );
        if (missingDefault) continue;
        const message = createRemotePayload(
          transport,
          "command",
          definition.name,
        );
        expect(
          validateRemotePayload(
            stringifyPayload(message),
            transport,
            "command",
          ),
          `${transport} ${definition.name}`,
        ).toBe(JSON.stringify(message));
      }
    }
  });

  it("accepts set_volume values within 0-100 for MQTT and UnifiedPush", () => {
    expect(
      COMMANDS.find((command) => command.name === "set_volume")?.fields,
    ).toEqual([expect.objectContaining({ key: "volume", min: 0, max: 100 })]);
    for (const transport of ["mqtt", "unifiedpush"] as const) {
      const payload = (data: unknown) =>
        JSON.stringify({
          ...createRemotePayload(transport, "command", "set_volume"),
          data,
        });
      for (const volume of [0, 40, 100]) {
        expect(
          JSON.parse(
            validateRemotePayload(payload({ volume }), transport, "command"),
          ).data,
        ).toEqual({ volume });
      }
      for (const data of [{}, { volume: "" }]) {
        expect(() =>
          validateRemotePayload(payload(data), transport, "command"),
        ).toThrow("Volume (0-100) is required for Set volume.");
      }
      for (const volume of [-1, 101]) {
        expect(() =>
          validateRemotePayload(payload({ volume }), transport, "command"),
        ).toThrow("Volume (0-100) must be at least 0 and at most 100.");
      }
      for (const volume of [4.5, "40", true]) {
        expect(() =>
          validateRemotePayload(payload({ volume }), transport, "command"),
        ).toThrow("Volume (0-100) has an invalid value.");
      }
      // Out-of-range values stay editable in the form so they can be fixed.
      expect(
        assertEditablePayload(payload({ volume: 150 }), transport, "command"),
      ).toMatchObject({ data: { volume: 150 } });
    }
  });

  it("preserves custom metadata and changes only requested command fields", () => {
    const original = {
      ...createRemotePayload("unifiedpush", "command"),
      messageId: "request-1",
      wakeScreen: true,
      arbitrary: { future: true },
    };
    const next = changeDataField(
      changeCommand(original, "go_to_url"),
      "url",
      "https://example.net",
    );
    expect(next).toMatchObject({
      type: "command",
      command: "go_to_url",
      data: { url: "https://example.net" },
      messageId: "request-1",
      wakeScreen: true,
      arbitrary: { future: true },
    });
    expect(next).not.toHaveProperty("data.message");
    expect(
      changeTopLevelField(next, "messageId", undefined),
    ).not.toHaveProperty("messageId");
  });

  it("updates typed settings without dropping other settings, JSON-only keys or message properties", () => {
    const original = {
      ...createRemotePayload("unifiedpush", "settings"),
      messageId: "1",
      data: {
        settings: { "appearance.theme": "LIGHT", "future.custom": [1, 2] },
      },
    };
    const withBoolean = addDefaultSetting(
      original,
      "web_browsing.allow_refresh",
    );
    const withArray = changeSetting(
      withBoolean,
      "web_browsing.address_bar_actions",
      ["BACK", "HOME"],
    );
    const updated = changeSetting(withArray, "appearance.theme", "DARK");
    const parsed = parseRemotePayload(
      stringifyPayload(updated),
      "unifiedpush",
      "settings",
    );
    expect(parsed.data).toEqual({
      settings: {
        "appearance.theme": "DARK",
        "future.custom": [1, 2],
        "web_browsing.allow_refresh": false,
        "web_browsing.address_bar_actions": ["BACK", "HOME"],
      },
    });
    expect(parsed.messageId).toBe("1");
    expect(
      assertEditablePayload(
        stringifyPayload(parsed),
        "unifiedpush",
        "settings",
      ),
    ).toEqual(parsed);
    expect(
      changeSetting(parsed, "future.custom", undefined),
    ).not.toHaveProperty("data.settings.future.custom");
  });

  it("defaults the kiosk control panel tap count to 10 and validates its range", () => {
    const key = "web_browsing.kiosk_control_panel_taps";
    for (const transport of ["mqtt", "unifiedpush"] as const) {
      const message = addDefaultSetting(
        createRemotePayload(transport, "settings"),
        key,
      );
      expect(message.data).toMatchObject({ settings: { [key]: 10 } });
      expect(
        validateRemotePayload(stringifyPayload(message), transport, "settings"),
      ).toBe(JSON.stringify(message));
      const atMaximum = changeSetting(message, key, 30);
      expect(
        validateRemotePayload(
          stringifyPayload(atMaximum),
          transport,
          "settings",
        ),
      ).toBe(JSON.stringify(atMaximum));
      for (const count of [9, 31]) {
        const outOfRange = stringifyPayload(changeSetting(message, key, count));
        expect(
          assertEditablePayload(outOfRange, transport, "settings").data,
        ).toMatchObject({ settings: { [key]: count } });
        expect(() =>
          validateRemotePayload(outOfRange, transport, "settings"),
        ).toThrow(
          "Kiosk Control Panel Taps must be at least 10 and at most 30.",
        );
      }
    }
  });

  it("rejects malformed form values without silently replacing JSON data", () => {
    const invalid =
      '{ "type": "settings", "data": { "settings": { "appearance.theme": "INVALID" } } }';
    expect(() =>
      assertEditablePayload(invalid, "unifiedpush", "settings"),
    ).toThrow("appearance.theme");
    expect(() =>
      validateRemotePayload(invalid, "unifiedpush", "settings"),
    ).toThrow("appearance.theme");
    expect(() => parseRemotePayload("{", "unifiedpush", "settings")).toThrow(
      "valid JSON",
    );
    expect(() =>
      parseRemotePayload(
        '{"type":"command","command":"toast"}',
        "unifiedpush",
        "settings",
      ),
    ).toThrow('type must be "settings"');
    expect(() =>
      assertEditablePayload(
        '{"type":"command","command":"future_command"}',
        "unifiedpush",
        "command",
      ),
    ).toThrow("JSON tab");
    expect(
      validateRemotePayload(
        '{"type":"command","command":"future_command"}',
        "unifiedpush",
        "command",
      ),
    ).toContain("future_command");
    expect(() =>
      validateRemotePayload(
        '{"type":"command","command":"launch_package"}',
        "unifiedpush",
        "command",
      ),
    ).toThrow("Package name is required");
    expect(() =>
      validateRemotePayload(
        '{"type":"settings","data":{"settings":{}}}',
        "unifiedpush",
        "settings",
      ),
    ).toThrow("at least one setting");
    expect(() =>
      validateRemotePayload(
        '{"type":"settings","data":{"settings":{"web_browsing.allow_refresh":"yes"}}}',
        "unifiedpush",
        "settings",
      ),
    ).toThrow("invalid value");
    expect(() =>
      validateRemotePayload(
        '{"type":"command","command":"toast","targetInstances":"all"}',
        "unifiedpush",
        "command",
      ),
    ).toThrow("array of strings");
  });

  it("checks shared metadata without dropping unknown fields or commands", () => {
    const accepted = {
      command: "future_command",
      targetInstances: ["one", "two"],
      wakeScreen: false,
      futureFlag: { nested: true },
    };
    expect(
      validateRemotePayload(JSON.stringify(accepted), "mqtt", "command"),
    ).toBe(JSON.stringify(accepted));
    for (const invalid of [
      { command: "toast", messageId: 3 },
      { command: "toast", targetUsernames: ["ok", false] },
      { command: "toast", wakeScreen: "true" },
      { command: "toast", interact: 1 },
    ]) {
      expect(() =>
        validateRemotePayload(JSON.stringify(invalid), "mqtt", "command"),
      ).toThrow();
    }
    expect(() =>
      validateRemotePayload(
        JSON.stringify({
          data: { settings: { "mqtt.connection.server_port": 1.5 } },
        }),
        "mqtt",
        "settings",
      ),
    ).toThrow("mqtt.connection.server_port");
    expect(() =>
      validateRemotePayload(
        JSON.stringify({
          data: { settings: { "mqtt.enabled": true } },
          showToast: "yes",
        }),
        "mqtt",
        "settings",
      ),
    ).toThrow("showToast must be a boolean");
  });

  it("normalises target lists without duplicates or blank entries", () => {
    expect(splitTargets(" abc, def\nabc, \n")).toEqual(["abc", "def"]);
  });
});

describe("Android-managed settings catalogue", () => {
  it("covers every app restriction with the correct type and enum values", () => {
    const restrictionsXml = readFileSync(
      new URL(
        "../../../../app/src/main/res/xml/app_restrictions.xml",
        import.meta.url,
      ),
      "utf8",
    );
    const arraysXml = readFileSync(
      new URL(
        "../../../../app/src/main/res/values/arrays.xml",
        import.meta.url,
      ),
      "utf8",
    );
    const arrayValues = new Map<string, string[]>();
    for (const match of arraysXml.matchAll(
      /<string-array\b[^>]*\bname="([^"]+)"[^>]*>([\s\S]*?)<\/string-array>/g,
    )) {
      arrayValues.set(
        match[1],
        [...match[2].matchAll(/<item>(.*?)<\/item>/g)].map((item) => item[1]),
      );
    }
    expect(arrayValues.size).toBeGreaterThan(0);
    const restrictions = [
      ...restrictionsXml.matchAll(/<restriction\s+([\s\S]*?)\/>/g),
    ].map((match) => {
      const attributes = Object.fromEntries(
        [...match[1].matchAll(/android:([\w]+)="([^"]+)"/g)].map(
          (attribute) => [attribute[1], attribute[2]],
        ),
      );
      return attributes;
    });
    const restrictionKeys = restrictions.map((restriction) => restriction.key);
    const catalogKeys = SETTINGS_CATALOG.map((setting) => setting.key);
    const expectedKeys = new Set(restrictionKeys);
    const actualKeys = new Set(catalogKeys);
    const duplicateKeys = (keys: string[]) =>
      [
        ...new Set(keys.filter((key, index) => keys.indexOf(key) !== index)),
      ].sort();

    expect({
      missingFromCatalog: [...expectedKeys]
        .filter((key) => !actualKeys.has(key))
        .sort(),
      unexpectedInCatalog: [...actualKeys]
        .filter((key) => !expectedKeys.has(key))
        .sort(),
      duplicateRestrictionKeys: duplicateKeys(restrictionKeys),
      duplicateCatalogKeys: duplicateKeys(catalogKeys),
    }).toEqual({
      missingFromCatalog: [],
      unexpectedInCatalog: [],
      duplicateRestrictionKeys: [],
      duplicateCatalogKeys: [],
    });

    const byKey = new Map(
      SETTINGS_CATALOG.map((setting) => [setting.key, setting]),
    );
    for (const restriction of restrictions) {
      const setting = byKey.get(restriction.key);
      expect(setting, restriction.key).toBeDefined();
      expect(setting?.kind).toBe(
        {
          bool: "boolean",
          string: "string",
          integer: "integer",
          choice: "choice",
          "multi-select": "multi-select",
        }[restriction.restrictionType],
      );
      if (restriction.entryValues) {
        const values = arrayValues.get(
          restriction.entryValues.replace("@array/", ""),
        );
        expect(values, `Missing ${restriction.entryValues}`).toBeDefined();
        expect(setting?.options).toEqual(values);
      }
    }
  });
});
