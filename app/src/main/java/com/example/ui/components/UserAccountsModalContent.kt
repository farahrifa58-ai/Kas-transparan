package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.GroupAdd
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.KasGroup
import com.example.data.model.KasGroupMember
import com.example.data.model.KasMemberRole
import com.example.ui.KasUiState
import com.example.ui.KasViewModel
import com.example.ui.theme.ExpenseRed
import com.example.ui.theme.IncomeGreen
import com.example.ui.theme.SectionAccent
import com.example.ui.theme.SoftCardBorderColor
import com.example.ui.theme.SoftSuccessBg
import com.example.ui.theme.SoftSuccessFg

@Composable
fun UserAccountsModalContent(
    state: KasUiState,
    viewModel: KasViewModel,
    accent: SectionAccent,
    isEn: Boolean,
    onSignOut: () -> Unit
) {
    val activeGroup = state.activeGroup
    val members = activeGroup?.members.orEmpty()
    val signedInEmail = state.signedInEmail ?: state.linkedTreasurerEmail ?: "-"
    val isAdmin = state.isAdmin

    var newEmail by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("") }
    var selectedRole by remember { mutableStateOf(KasMemberRole.EDITOR) }
    var inlineError by remember { mutableStateOf<String?>(null) }

    var memberPendingRemoval by remember { mutableStateOf<KasGroupMember?>(null) }
    var showCreateGroupDialog by remember { mutableStateOf(false) }
    var newGroupName by remember { mutableStateOf("") }

    // 1. Active Signed-In Account Card
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accent.container.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, accent.tint.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isEn) "Signed-In Google Account" else "Akun Google Aktif",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = accent.tint
                    )
                    Text(
                        text = signedInEmail,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                RolePill(
                    role = state.currentUserRole,
                    accent = accent
                )
            }

            OutlinedButton(
                onClick = onSignOut,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("btn_switch_google_account"),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, accent.tint.copy(alpha = 0.4f))
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Logout,
                    contentDescription = null,
                    tint = accent.tint,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isEn) "Switch Account / Sign Out" else "Ganti Akun / Keluar",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = accent.tint
                )
            }
        }
    }

    // 2. Shared Cashbooks Switcher
    if (state.availableGroups.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isEn) "Shared Cashbooks (${state.availableGroups.size})" else "Buku Kas Bersama (${state.availableGroups.size})",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                TextButton(
                    onClick = {
                        newGroupName = ""
                        showCreateGroupDialog = true
                    },
                    modifier = Modifier.testTag("btn_open_create_group_dialog"),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isEn) "New Book" else "Buku Baru",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                    )
                }
            }

            state.availableGroups.forEach { group ->
                val isSelected = group.id == activeGroup?.id
                val myRole = group.roleForUser(
                    state.currentUserUid.takeIf { it.isNotBlank() },
                    signedInEmail.takeIf { it != "-" }
                )
                Surface(
                    onClick = {
                        if (!isSelected) viewModel.switchActiveGroup(group.id)
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                    border = BorderStroke(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary else SoftCardBorderColor
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("group_switch_${group.id}")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.SwapHoriz,
                            contentDescription = null,
                            tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = group.groupName.ifBlank { "Kas Transparan" },
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${group.members.size}/${KasGroup.MAX_MEMBERS} ${if (isEn) "accounts" else "akun"} • ${myRole.rawValue} • ${group.publicKasId}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

    // 3. Team Members List (Max 5)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (isEn) "Authorized Users" else "Daftar Akun Pengelola",
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface
        )
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = accent.container
        ) {
            Text(
                text = "${members.size}/${KasGroup.MAX_MEMBERS} ${if (isEn) "Accounts" else "Akun"}",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = accent.tint,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }

    if (members.isEmpty()) {
        Text(
            text = if (isEn) "Synchronizing member list..." else "Menyinkronkan daftar akun tim...",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            members.forEach { member ->
                val isOwner = activeGroup?.ownerEmail.equals(member.email, ignoreCase = true)
                val memberRole = member.resolvedRole()
                val isActiveStatus = member.status.equals("ACTIVE", ignoreCase = true)

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, SoftCardBorderColor.copy(alpha = 0.8f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(accent.container),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = member.displayName.ifBlank { member.email }.firstOrNull()?.uppercase() ?: "U",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                    color = accent.tint
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = member.displayName.ifBlank { member.email.substringBefore("@") },
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = member.email,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            RolePill(role = memberRole, accent = accent)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = if (isActiveStatus) SoftSuccessBg else MaterialTheme.colorScheme.surface
                                ) {
                                    Text(
                                        text = if (isActiveStatus) (if (isEn) "Active" else "Aktif")
                                        else (if (isEn) "Waiting Login" else "Menunggu Login"),
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (isActiveStatus) SoftSuccessFg else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                if (isOwner) {
                                    Text(
                                        text = if (isEn) "• Owner" else "• Pemilik Utama",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }

                            if (isAdmin && !isOwner) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val nextRole = if (memberRole == KasMemberRole.ADMIN) KasMemberRole.EDITOR else KasMemberRole.ADMIN
                                    TextButton(
                                        onClick = { viewModel.updateGroupMemberRole(member.email, nextRole) },
                                        enabled = !state.isLoading,
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("btn_toggle_role_${member.email}"),
                                        contentPadding = PaddingValues(horizontal = 8.dp)
                                    ) {
                                        Text(
                                            text = if (nextRole == KasMemberRole.ADMIN) (if (isEn) "Make Admin" else "Jadikan Admin")
                                            else (if (isEn) "Make Editor" else "Jadikan Editor"),
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold)
                                        )
                                    }
                                    IconButton(
                                        onClick = { memberPendingRemoval = member },
                                        enabled = !state.isLoading,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("btn_remove_member_${member.email}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = if (isEn) "Remove member" else "Hapus akun",
                                            tint = ExpenseRed,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

    // 4. Add Member Section (Admin Only) or Editor Info Notice
    if (!isAdmin) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (isEn)
                    "You are signed in as Editor. You can add, edit, and void transactions and sync to the public web link. Only an Admin can invite or remove user accounts."
                else
                    "Anda masuk sebagai Editor. Anda dapat mencatat, mengubah, membatalkan transaksi, dan langsung tersinkron ke link web publik. Hanya Admin yang dapat menambah atau menghapus akun tim.",
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(12.dp)
            )
        }
    } else if (members.size >= KasGroup.MAX_MEMBERS) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = SoftSuccessBg,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = if (isEn)
                    "Maximum limit of 5 accounts reached for this cashbook. Remove an account above if you want to invite someone else."
                else
                    "Kuota maksimal 5 akun pengguna pada buku kas ini sudah terpenuhi. Hapus salah satu akun di atas jika ingin mengganti pengelola.",
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                color = SoftSuccessFg,
                modifier = Modifier.padding(12.dp)
            )
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.GroupAdd,
                    contentDescription = null,
                    tint = accent.tint,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (isEn) "Add Admin or Editor (Max 5)" else "Tambah Akun Admin / Editor (Maks. 5)",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = accent.tint
                )
            }

            OutlinedTextField(
                value = newEmail,
                onValueChange = {
                    newEmail = it
                    inlineError = null
                },
                label = { Text(if (isEn) "Google Account Email" else "Email Akun Google") },
                placeholder = { Text("bendahara2@gmail.com") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_member_email"),
                shape = RoundedCornerShape(12.dp)
            )

            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text(if (isEn) "Member Name / Title (Optional)" else "Nama / Jabatan (Opsional)") },
                placeholder = { Text("Contoh: Sekretaris RT") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("input_member_name"),
                shape = RoundedCornerShape(12.dp)
            )

            Text(
                text = if (isEn) "Access Role:" else "Peran Akses:",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedRole == KasMemberRole.EDITOR,
                    onClick = { selectedRole = KasMemberRole.EDITOR },
                    leadingIcon = {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = {
                        Text(
                            text = if (isEn) "Editor (Input Data)" else "Editor (Input Kas)",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = accent.container,
                        selectedLabelColor = accent.tint,
                        selectedLeadingIconColor = accent.tint
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("role_chip_editor")
                )

                FilterChip(
                    selected = selectedRole == KasMemberRole.ADMIN,
                    onClick = { selectedRole = KasMemberRole.ADMIN },
                    leadingIcon = {
                        Icon(Icons.Default.AdminPanelSettings, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = {
                        Text(
                            text = if (isEn) "Admin (Full Access)" else "Admin (Penuh)",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = accent.container,
                        selectedLabelColor = accent.tint,
                        selectedLeadingIconColor = accent.tint
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("role_chip_admin")
                )
            }

            Text(
                text = if (selectedRole == KasMemberRole.ADMIN) {
                    if (isEn) "Admin: full control including initial balance, group settings, and managing up to 5 accounts."
                    else "Admin: akses penuh termasuk atur saldo awal, profil grup, input kas, kelola akun, & sinkron ke link web."
                } else {
                    if (isEn) "Editor: can record, edit, and void transactions and sync directly to the public web link."
                    else "Editor: dapat ikut input pemasukan/pengeluaran, edit/batalkan transaksi, dan langsung tersinkron ke link web."
                },
                style = MaterialTheme.typography.labelSmall.copy(lineHeight = 16.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            inlineError?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Button(
                onClick = {
                    val trimmed = newEmail.trim()
                    if (trimmed.isBlank() || !trimmed.contains("@")) {
                        inlineError = if (isEn) "Please enter a valid Google email." else "Masukkan alamat email Google yang valid."
                        return@Button
                    }
                    viewModel.addGroupMember(
                        email = trimmed,
                        displayName = newName.trim(),
                        role = selectedRole
                    ) { result ->
                        if (result.isSuccess) {
                            newEmail = ""
                            newName = ""
                            inlineError = null
                        } else {
                            inlineError = result.exceptionOrNull()?.localizedMessage
                        }
                    }
                },
                enabled = !state.isLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("btn_add_group_member"),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = accent.tint,
                    contentColor = Color.White
                )
            ) {
                Icon(Icons.Default.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isEn) "Add User Account" else "Tambahkan Akun Pengguna",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                )
            }

            Text(
                text = if (isEn)
                    "Tip: Ask your teammate to sign in with the invited Google email on Kas Transparan. All entries sync automatically across devices and to the web link."
                else
                    "Tips: Minta rekan pengelola login dengan Email Google tersebut di aplikasi Kas Transparan pada HP masing-masing agar data langsung tersinkron & tampil di link web.",
                style = MaterialTheme.typography.labelSmall.copy(lineHeight = 15.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    // Confirm removal dialog
    memberPendingRemoval?.let { target ->
        AlertDialog(
            onDismissRequest = { memberPendingRemoval = null },
            title = {
                Text(
                    text = if (isEn) "Remove User Access?" else "Hapus Akses Akun?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = if (isEn)
                        "Remove ${target.email} from this cashbook? They will immediately lose access to view or edit transactions."
                    else
                        "Hapus ${target.email} dari buku kas ini? Akun tersebut tidak akan bisa lagi melihat atau menginput transaksi."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.removeGroupMember(target.email)
                        memberPendingRemoval = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ExpenseRed)
                ) {
                    Text(if (isEn) "Remove" else "Hapus")
                }
            },
            dismissButton = {
                TextButton(onClick = { memberPendingRemoval = null }) {
                    Text(if (isEn) "Cancel" else "Batal")
                }
            }
        )
    }

    // Create new shared cashbook dialog
    if (showCreateGroupDialog) {
        AlertDialog(
            onDismissRequest = { showCreateGroupDialog = false },
            title = {
                Text(
                    text = if (isEn) "Create New Shared Cashbook" else "Buat Buku Kas Bersama Baru",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                OutlinedTextField(
                    value = newGroupName,
                    onValueChange = { newGroupName = it },
                    label = { Text(if (isEn) "Cashbook Name" else "Nama Buku Kas") },
                    placeholder = { Text("Contoh: Kas Panitia Masjid") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("input_new_group_name")
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newGroupName.isNotBlank()) {
                            viewModel.createNewSharedGroup(newGroupName) {
                                showCreateGroupDialog = false
                            }
                        }
                    },
                    enabled = newGroupName.isNotBlank() && !state.isLoading,
                    modifier = Modifier.testTag("btn_confirm_create_group")
                ) {
                    Text(if (isEn) "Create" else "Buat")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateGroupDialog = false }) {
                    Text(if (isEn) "Cancel" else "Batal")
                }
            }
        )
    }
}

@Composable
private fun RolePill(role: KasMemberRole, accent: SectionAccent) {
    val isRoleAdmin = role == KasMemberRole.ADMIN
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isRoleAdmin) accent.container else MaterialTheme.colorScheme.secondaryContainer
    ) {
        Text(
            text = if (isRoleAdmin) "ADMIN" else "EDITOR",
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.ExtraBold,
                fontSize = 10.5.sp
            ),
            color = if (isRoleAdmin) accent.tint else MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}
