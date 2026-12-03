package com.trickshotmlg.ftbbackupssmb.smb;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMB2MessageCommandCode;
import com.hierynomus.mssmb2.SMBApiException;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SmbFailureMappingTest {
    @ParameterizedTest
    @CsvSource({"STATUS_OBJECT_NAME_NOT_FOUND,NOT_FOUND", "STATUS_ACCESS_DENIED,PERMISSION_DENIED", "STATUS_LOGON_FAILURE,AUTHENTICATION_FAILED", "STATUS_OBJECT_NAME_COLLISION,ALREADY_EXISTS"})
    void mapsProtocolStatuses(NtStatus status, StorageException.Kind expected) {
        SMBApiException smb=new SMBApiException(status.getValue(), SMB2MessageCommandCode.SMB2_CREATE, "server response", null);
        assertEquals(expected,SmbStorage.failure("unit test",smb).kind());
    }
    @Test void unknownProtocolStatusRemainsAnOtherFailure() {
        SMBApiException smb=new SMBApiException(0xC0000001L,SMB2MessageCommandCode.SMB2_CREATE,"response",null);
        assertEquals(StorageException.Kind.OTHER,SmbStorage.failure("unit test",smb).kind());
    }

    @ParameterizedTest
    @CsvSource({"java.net.SocketTimeoutException,TIMEOUT", "java.net.ConnectException,CONNECTION_FAILED", "java.io.IOException,CONNECTION_FAILED"})
    void mapsTransportFailures(String ignored, StorageException.Kind expected) {
        Exception cause=expected==StorageException.Kind.TIMEOUT?new java.net.SocketTimeoutException():new java.io.IOException();
        assertEquals(expected,SmbStorage.failure("unit test",cause).kind());
    }
}
