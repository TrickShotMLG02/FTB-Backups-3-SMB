package com.trickshotmlg.ftbbackupssmb;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdministratorPermissionsTest {
    @Test
    void requiresPermissionLevelThreeForCommandsAndCompletion() {
        assertFalse(AdministratorPermissions.isAdministrator(2));
        assertTrue(AdministratorPermissions.isAdministrator(3));
        assertTrue(AdministratorPermissions.isAdministrator(4));
    }
}
