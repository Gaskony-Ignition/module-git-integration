package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ViewDiffTest {

    private static final String OLD = """
            {"custom": {}, "params": {}, "props": {},
             "root": {"type": "ia.container.flex", "meta": {"name": "root"}, "props": {"direction": "column"},
              "children": [
               {"type": "ia.container.flex", "meta": {"name": "FlexContainer"}, "position": {"basis": "100px"},
                "children": [
                 {"type": "ia.display.label", "meta": {"name": "Label_1"}, "position": {"basis": "32px"},
                  "props": {"text": "old", "style": {"color": "red"}}},
                 {"type": "ia.input.button", "meta": {"name": "Gone"}}
                ]},
               {"type": "ia.display.label", "meta": {"name": "Same"}, "props": {"text": "x"}}
              ]}}
            """;

    private static final String NEW = """
            {"custom": {}, "params": {}, "props": {},
             "root": {"type": "ia.container.flex", "meta": {"name": "root"}, "props": {"direction": "column"},
              "children": [
               {"type": "ia.container.flex", "meta": {"name": "FlexContainer"}, "position": {"basis": "100px"},
                "children": [
                 {"type": "ia.display.label", "meta": {"name": "Label_1"}, "position": {"basis": "48px"},
                  "props": {"text": "new", "style": {}},
                  "events": {"dom": {"onClick": {"type": "script", "config": {"script": "print 1"}}}}},
                 {"type": "ia.display.icon", "meta": {"name": "Icon"}}
                ]},
               {"type": "ia.display.label", "meta": {"name": "Same"}, "props": {"text": "x"}}
              ]}}
            """;

    @Test
    void addedRemovedAndChangedComponentsByPathWithEachChangedValue() {
        List<ViewDiff.Component> d = ViewDiff.compare(OLD, NEW);
        assertThat(d).extracting(ViewDiff.Component::path, ViewDiff.Component::change).containsExactly(
                org.assertj.core.groups.Tuple.tuple("root/FlexContainer/Label_1", "changed"),
                org.assertj.core.groups.Tuple.tuple("root/FlexContainer/Icon", "added"),
                org.assertj.core.groups.Tuple.tuple("root/FlexContainer/Gone", "removed"));
        ViewDiff.Component label = d.get(0);
        assertThat(label.type()).isEqualTo("ia.display.label");
        assertThat(label.values()).containsExactly(
                new ViewDiff.Value("events.dom.onClick.config.script", null, "print 1"),
                new ViewDiff.Value("events.dom.onClick.type", null, "script"),
                new ViewDiff.Value("position.basis", "32px", "48px"),
                new ViewDiff.Value("props.style", null, "{}"),
                new ViewDiff.Value("props.style.color", "red", null),
                new ViewDiff.Value("props.text", "old", "new"));
        assertThat(d.get(1).values()).isEmpty();
    }

    @Test
    void aNewOrDeletedViewListsEveryComponent() {
        assertThat(ViewDiff.compare("", NEW)).extracting(ViewDiff.Component::path).containsExactly(
                "root", "root/FlexContainer", "root/FlexContainer/Label_1", "root/FlexContainer/Icon", "root/Same");
        assertThat(ViewDiff.compare(OLD, "")).allMatch((c) -> c.change().equals("removed")).hasSize(5);
    }

    @Test
    void anythingNotAViewIsNull() {
        assertThat(ViewDiff.compare("not json {", NEW)).isNull();
        assertThat(ViewDiff.compare("{\"a\": 1}", NEW)).isNull();
        assertThat(ViewDiff.compare("[1, 2]", "[1]")).isNull();
        assertThat(ViewDiff.compare("", "")).isNull();
        assertThat(ViewDiff.compare(OLD, OLD)).isEmpty();
        assertThat(ViewDiff.isView("com.inductiveautomation.perspective/views/Main/view.json")).isTrue();
        assertThat(ViewDiff.isView("view.json")).isTrue();
        assertThat(ViewDiff.isView("views/Main/resource.json")).isFalse();
        assertThat(ViewDiff.isView("notview.json")).isFalse();
    }

    @Test
    void aLongValueIsCut() {
        String big = "x".repeat(ViewDiff.MAX_VALUE + 50);
        String a = "{\"root\": {\"meta\": {\"name\": \"root\"}, \"props\": {\"text\": \"a\"}}}";
        String b = "{\"root\": {\"meta\": {\"name\": \"root\"}, \"props\": {\"text\": \"" + big + "\"}}}";
        String shown = ViewDiff.compare(a, b).get(0).values().get(0).newValue();
        assertThat(shown).hasSize(ViewDiff.MAX_VALUE + 1).endsWith("…");
    }
}
