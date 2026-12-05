package com.trickshotmlg.ftbbackupssmb;

import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdministratorPermissionsTest {
    @Test
    void commandAdminPermissionMatchesLevelThreeAndRejectsLevelTwo() {
        LevelBasedPermissionSet administrator = LevelBasedPermissionSet.forLevel(PermissionLevel.ADMINS);
        LevelBasedPermissionSet gamemaster = LevelBasedPermissionSet.forLevel(PermissionLevel.GAMEMASTERS);

        assertEquals(3, PermissionLevel.ADMINS.id());
        assertTrue(AdministratorPermissions.isAdministrator(administrator));
        assertFalse(AdministratorPermissions.isAdministrator(gamemaster));
    }
}
