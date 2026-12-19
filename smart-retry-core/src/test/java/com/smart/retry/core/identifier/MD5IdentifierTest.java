package com.smart.retry.core.identifier;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class MD5IdentifierTest {

    @Test
    void identifiesTaskCodeAndArgumentsAsLowercaseMd5() {
        assertEquals("6694b4a0fe61e8bbce0622df3407b989", new MD5Identifier().identify("order.create", "payload"));
    }

    @Test
    void separatorAndInputChangesChangeIdentifier() {
        MD5Identifier identifier = new MD5Identifier();
        assertNotEquals(identifier.identify("order.create", "payload"), identifier.identify("ordercreate", "payload"));
        assertNotEquals(identifier.identify("order.create", "payload"), identifier.identify("order.create", "other"));
    }

    @Test
    void emptyAndBlankInputsRemainDistinct() {
        MD5Identifier identifier = new MD5Identifier();
        assertNotEquals(identifier.identify("", ""), identifier.identify(" ", ""));
        assertNotEquals(identifier.identify("task", ""), identifier.identify("task", " "));
    }
}
