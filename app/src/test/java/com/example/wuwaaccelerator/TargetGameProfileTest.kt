package com.example.wuwaaccelerator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TargetGameProfileTest {
    @Test
    fun resolvesSamsungStorePackageOnly() {
        var requestedPackage: String? = null
        val uid = TargetGameProfile.resolveUid { packageName ->
            requestedPackage = packageName
            10123
        }
        assertEquals(TargetGameProfile.PACKAGE_NAME, requestedPackage)
        assertEquals(10123, uid)
    }

    @Test
    fun returnsNullWhenSamsungStoreVersionIsMissing() {
        assertNull(TargetGameProfile.resolveUid { null })
    }

    @Test
    fun rejectsNonPositiveUid() {
        assertNull(TargetGameProfile.resolveUid { 0 })
        assertNull(TargetGameProfile.resolveUid { -1 })
    }

    @Test
    fun convertsPackageLookupFailureToNull() {
        assertNull(TargetGameProfile.resolveUid { throw IllegalStateException("not installed") })
    }
    @Test
    fun parsesOnlyExactSamsungStorePackageUid() {
        assertEquals(
            10123,
            TargetGameProfile.parseShellPackageUid(
                "package:com.kurogame.wutheringwaves.samsung uid:10123"
            )
        )
        assertNull(
            TargetGameProfile.parseShellPackageUid(
                "package:com.kurogame.wutheringwaves.samsung.global uid:10123"
            )
        )
    }

    @Test
    fun rejectsMissingInvalidOrAmbiguousShellUid() {
        assertNull(TargetGameProfile.parseShellPackageUid(null))
        assertNull(TargetGameProfile.parseShellPackageUid("package:com.kurogame.wutheringwaves.samsung uid:0"))
        assertNull(
            TargetGameProfile.parseShellPackageUid(
                "package:com.kurogame.wutheringwaves.samsung uid:10123\\n" +
                    "package:com.kurogame.wutheringwaves.samsung uid:10124"
            )
        )
    }

}
