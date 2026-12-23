package com.operametrix.ignition.git.managers;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A loose file at a project's root is never imported as a resource (it became an empty folder). */
class LooseRootFileTest {

    @Test
    void aLooseRootFileIsNotAResource() {
        assertThat(GitProjectManager.isAnIgnitionResource("README.md")).isFalse();
        assertThat(GitProjectManager.isAnIgnitionResource(".gitattributes")).isFalse();
        assertThat(GitProjectManager.isAnIgnitionResource("project.json")).isFalse();
    }

    @Test
    void filesBelowAModuleFolderStillAre() {
        assertThat(GitProjectManager.isAnIgnitionResource("ignition/script-python/util/code.py")).isTrue();
        assertThat(GitProjectManager.isAnIgnitionResource(
                "com.inductiveautomation.perspective/views/Main/view.json")).isTrue();
        assertThat(GitProjectManager.isAnIgnitionResource("tags/default.json")).isFalse();
    }
}
