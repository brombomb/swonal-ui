package com.swonal.wear.companion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swonal.wear.shared.SwonalFeedItem
import com.swonal.wear.shared.SwonalFriend
import com.swonal.wear.shared.SwonalNostrIdentity
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

private enum class SwocialSubTab { FEED, FRIENDS }

@Composable
fun SwocialScreen(
    identity: SwonalNostrIdentity?,
    friends: List<SwonalFriend>,
    feed: List<SwonalFeedItem>,
    isLoading: Boolean,
    feedback: String?,
    onSyncFeed: () -> Unit,
    onAddFriend: (npubOrHex: String, displayName: String) -> Unit,
    onReact: (eventId: String, authorPubkey: String, emoji: String) -> Unit
) {
    var subTab by remember { mutableStateOf(SwocialSubTab.FEED) }
    var npubInput by remember { mutableStateOf("") }
    var nicknameInput by remember { mutableStateOf("") }
    var copiedNotice by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = SwonalMobileColors.TextPrimary,
        unfocusedTextColor = SwonalMobileColors.TextPrimary,
        focusedContainerColor = SwonalMobileColors.FieldBg,
        unfocusedContainerColor = SwonalMobileColors.FieldBg,
        focusedBorderColor = SwonalMobileColors.Cyan,
        unfocusedBorderColor = SwonalMobileColors.Border,
        focusedLabelColor = SwonalMobileColors.Cyan,
        unfocusedLabelColor = SwonalMobileColors.TextMuted
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Identity & Sync header card
        SwonalGlassCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "SWOCIAL",
                        color = SwonalMobileColors.Cyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.4.sp
                    )
                    Text(
                        text = identity?.userName?.takeIf { it.isNotBlank() } ?: "Connect to Kiosk",
                        color = SwonalMobileColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
                OutlinedButton(
                    onClick = onSyncFeed,
                    enabled = !isLoading,
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, SwonalMobileColors.Cyan.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = SwonalMobileColors.Cyan),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (isLoading) "Syncing…" else "Sync",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            if (identity != null && identity.npub.isNotBlank()) {
                val shortNpub = if (identity.npub.length > 26) {
                    "${identity.npub.take(14)}…${identity.npub.takeLast(10)}"
                } else {
                    identity.npub
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(SwonalMobileColors.FieldBg)
                        .border(0.75.dp, SwonalMobileColors.Border, RoundedCornerShape(10.dp))
                        .clickable {
                            clipboard.setText(AnnotatedString(identity.npub))
                            copiedNotice = true
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = shortNpub,
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = if (copiedNotice) "COPIED" else "COPY NPUB",
                        color = SwonalMobileColors.Cyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }

            if (!feedback.isNullOrBlank()) {
                Text(
                    text = feedback,
                    color = SwonalMobileColors.Cyan,
                    fontSize = 12.sp
                )
            }
        }

        // Sub-tab switcher: Activity Feed | Friends
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                SwocialSubTab.FEED to "Activity (${feed.size})",
                SwocialSubTab.FRIENDS to "Friends (${friends.size})"
            ).forEach { (tab, label) ->
                val active = subTab == tab
                val shape = RoundedCornerShape(12.dp)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(shape)
                        .background(
                            if (active) SwonalMobileColors.Magenta.copy(alpha = 0.2f)
                            else SwonalMobileColors.FieldBg
                        )
                        .border(
                            1.dp,
                            if (active) SwonalMobileColors.Magenta else SwonalMobileColors.Border,
                            shape
                        )
                        .clickable { subTab = tab }
                        .padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = label,
                        color = if (active) SwonalMobileColors.TextPrimary else SwonalMobileColors.TextMuted,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        if (subTab == SwocialSubTab.FEED) {
            if (feed.isEmpty()) {
                SwonalGlassCard {
                    Text(
                        text = "No Swocial activity yet",
                        color = SwonalMobileColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Add friends by their npub and tap Sync to see workouts and shared routines from your Nostr relays.",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 12.5.sp
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(feed, key = { it.id }) { item ->
                        val title = item.payload["templateName"]?.jsonPrimitive?.contentOrNull
                            ?: item.payload["name"]?.jsonPrimitive?.contentOrNull
                            ?: item.payload["title"]?.jsonPrimitive?.contentOrNull
                            ?: if (item.kind == 30078) "Shared Routine" else "Workout Completed"
                        val totalVol = item.payload["totalVolume"]?.jsonPrimitive?.doubleOrNull
                            ?: item.payload["volumeLb"]?.jsonPrimitive?.doubleOrNull
                        val setsCount = item.payload["setCount"]?.jsonPrimitive?.intOrNull
                            ?: item.payload["sets"]?.jsonPrimitive?.intOrNull
                        val summaryParts = buildList {
                            if (totalVol != null && totalVol > 0.0) add("${totalVol.toInt()} lb vol")
                            if (setsCount != null && setsCount > 0) add("$setsCount sets")
                        }.joinToString(" · ")

                        SwonalGlassCard {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = item.authorName.ifBlank { item.authorPubkey.take(10) },
                                    color = SwonalMobileColors.Cyan,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                                Text(
                                    text = item.createdAt.take(10),
                                    color = SwonalMobileColors.TextMuted,
                                    fontSize = 11.sp
                                )
                            }
                            Text(
                                text = title,
                                color = SwonalMobileColors.TextPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                            if (summaryParts.isNotBlank()) {
                                Text(
                                    text = summaryParts,
                                    color = SwonalMobileColors.TextMuted,
                                    fontSize = 12.sp
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                listOf("💪", "🔥").forEach { emoji ->
                                    val count = item.reactions.count { it.emoji == emoji }
                                    val pillShape = RoundedCornerShape(999.dp)
                                    Row(
                                        modifier = Modifier
                                            .clip(pillShape)
                                            .background(SwonalMobileColors.FieldBg)
                                            .border(0.75.dp, SwonalMobileColors.Border, pillShape)
                                            .clickable { onReact(item.id, item.authorPubkey, emoji) }
                                            .padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = if (count > 0) "$emoji $count" else emoji,
                                            color = SwonalMobileColors.TextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // Friends tab: Add Friend + Connected Friends list
            SwonalGlassCard {
                Text(
                    text = "Add Friend",
                    color = SwonalMobileColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                OutlinedTextField(
                    value = npubInput,
                    onValueChange = { npubInput = it },
                    label = { Text("Friend npub1… or hex pubkey") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = nicknameInput,
                    onValueChange = { nicknameInput = it },
                    label = { Text("Display name (optional)") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        if (npubInput.isNotBlank()) {
                            onAddFriend(npubInput.trim(), nicknameInput.trim())
                            npubInput = ""
                            nicknameInput = ""
                        }
                    },
                    enabled = npubInput.isNotBlank(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SwonalMobileColors.Magenta,
                        contentColor = Color.White
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Add Friend", fontWeight = FontWeight.ExtraBold)
                }
            }

            if (friends.isEmpty()) {
                SwonalGlassCard {
                    Text(
                        text = "No friends added yet",
                        color = SwonalMobileColors.TextMuted,
                        fontSize = 13.sp
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(friends, key = { it.id.ifBlank { it.pubkeyHex } }) { friend ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(SwonalMobileColors.FieldBg)
                                .border(0.75.dp, SwonalMobileColors.Border, RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = friend.displayName.ifBlank { "Lifter" },
                                    color = SwonalMobileColors.TextPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (friend.npub.length > 24) {
                                        "${friend.npub.take(12)}…${friend.npub.takeLast(8)}"
                                    } else {
                                        friend.npub
                                    },
                                    color = SwonalMobileColors.TextMuted,
                                    fontSize = 11.5.sp
                                )
                            }
                            StatusPill(
                                text = "CONNECTED",
                                color = SwonalMobileColors.Emerald
                            )
                        }
                    }
                }
            }
        }
    }
}
