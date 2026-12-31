package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DocumentListReadTest {
    @Mock UserRepository users;
    @Mock FileUploadRepository files;
    @Mock DocumentVectorRepository vectors;
    @Mock OrgTagCacheService tags;
    @InjectMocks DocumentService documents;

    @Test
    void accessibleListUsesCurrentMembershipWithoutBackfillingOtherUploads() {
        FileUpload own = upload("42", FileUpload.STATUS_COMPLETED);
        User member = new User();
        member.setId(42L);
        when(users.findById(42L)).thenReturn(Optional.of(member));
        when(tags.getUserEffectiveOrgTags(member)).thenReturn(List.of("DEFAULT", "TEAM", "PARENT"));
        FileUpload pending = upload("42", FileUpload.STATUS_UPLOADING);
        FileUpload other = upload("43", FileUpload.STATUS_COMPLETED);
        when(files.findAccessibleFilesWithTags(eq("42"), anyList())).thenReturn(List.of(pending, own, other));

        assertThat(documents.getAccessibleFiles("42", "OLD")).containsExactly(own, other);
        verify(files).findAccessibleFilesWithTags(eq("42"), argThat(actual ->
                Set.copyOf(actual).equals(Set.of("DEFAULT", "TEAM", "PARENT"))));
        verifyNoMoreInteractions(files);
        verifyNoInteractions(vectors);
    }

    @Test
    void uploadsReadOnlyCurrentOwnerAndLeaveUnknownVectorizationStateUntouched() {
        FileUpload own = upload("42", FileUpload.STATUS_COMPLETED);
        own.setVectorizationErrorMessage("历史备注");
        when(files.findByUserId("42")).thenReturn(List.of(own, upload("42", FileUpload.STATUS_MERGING)));

        assertThat(documents.getUserUploadedFiles("42")).containsExactly(own);
        assertThat(own.getVectorizationStatus()).isNull();
        assertThat(own.getVectorizationErrorMessage()).isEqualTo("历史备注");
        verify(files).findByUserId("42");
        verifyNoMoreInteractions(files);
        verifyNoInteractions(vectors);
    }

    private FileUpload upload(String owner, int status) {
        FileUpload upload = new FileUpload();
        upload.setFileMd5("shared");
        upload.setUserId(owner);
        upload.setStatus(status);
        return upload;
    }
}
