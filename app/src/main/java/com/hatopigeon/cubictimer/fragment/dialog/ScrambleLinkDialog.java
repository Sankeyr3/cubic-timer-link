package com.hatopigeon.cubictimer.fragment.dialog;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.InputFilter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.FragmentManager;

import com.afollestad.materialdialogs.MaterialDialog;
import com.hatopigeon.cubicify.R;
import com.hatopigeon.cubictimer.link.OnlineClient;
import com.hatopigeon.cubictimer.link.ScrambleLink;
import com.hatopigeon.cubictimer.link.ScrambleSession;
import com.hatopigeon.cubictimer.utils.TTIntent;
import com.hatopigeon.cubictimer.utils.ThemeUtils;

import butterknife.BindView;
import butterknife.ButterKnife;
import butterknife.Unbinder;

/**
 * The online mode: asks for the name the first time, and then shows the friends to connect with one
 * of them and share the scrambles.
 */
public class ScrambleLinkDialog extends DialogFragment {
    private static final String TAG = "scramble_link_dialog";

    @BindView(R.id.message) TextView message;
    @BindView(R.id.name) EditText name;
    @BindView(R.id.progress) View progress;
    @BindView(R.id.friends) ViewGroup friendList;
    @BindView(R.id.button_action) TextView actionButton;
    @BindView(R.id.button_close) TextView closeButton;

    private Unbinder mUnbinder;
    private boolean connectedBefore;
    private boolean inviting;

    private final BroadcastReceiver linkReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (TTIntent.ACTION_LINK_CHANGED.equals(intent.getAction())) update();
        }
    };

    /** Shows it, unless it is already there. */
    public static void show(FragmentManager manager) {
        if (manager.findFragmentByTag(TAG) == null) new ScrambleLinkDialog().show(manager, TAG);
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        View dialogView = inflater.inflate(R.layout.dialog_scramble_link, container);
        mUnbinder = ButterKnife.bind(this, dialogView);

        getDialog().getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getDialog().getWindow().requestFeature(Window.FEATURE_NO_TITLE);
        return dialogView;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        connectedBefore = ScrambleLink.get().getState() != null;

        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(ScrambleLink.MAX_NAME)});
        name.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_DONE) return false;
            ScrambleLink.get().setMyName(name.getText().toString());
            return false; // Hides the keyboard
        });

        TTIntent.registerReceiver(linkReceiver, TTIntent.CATEGORY_UI_INTERACTIONS);
        update();
    }

    @Override
    public void onDestroyView() {
        TTIntent.unregisterReceiver(linkReceiver);
        // Nobody can see that it is still waiting without this dialog
        OnlineClient client = ScrambleLink.get().getClient();
        if (client != null && !requireActivity().isChangingConfigurations()) client.cancelCall();
        mUnbinder.unbind();
        super.onDestroyView();
    }

    private void update() {
        if (message == null || !isAdded()) return;
        ScrambleLink link = ScrambleLink.get();
        OnlineClient client = link.getClient();
        ScrambleSession.State state = link.getState();

        if (state != null && !connectedBefore) {
            // The timer shows it
            if (isResumed()) dismiss();
            else dismissAllowingStateLoss();
            return;
        }

        name.setVisibility(client == null ? View.VISIBLE : View.GONE);
        progress.setVisibility(View.GONE);
        actionButton.setVisibility(View.VISIBLE);
        friendList.removeAllViews();
        closeButton.setText(R.string.action_close);
        closeButton.setOnClickListener(v -> dismiss());

        if (client == null) {
            message.setText(R.string.online_choose_name);
            actionButton.setText(R.string.online_button_enter);
            actionButton.setOnClickListener(v -> link.setMyName(name.getText().toString()));
        } else if (state != null) {
            message.setText(getString(R.string.link_connected_message, state.peerName));
            actionButton.setText(R.string.link_button_disconnect);
            actionButton.setOnClickListener(v -> {
                link.disconnect();
                dismiss();
            });
        } else if (client.isOutdated()) {
            message.setText(R.string.online_outdated);
            actionButton.setVisibility(View.GONE);
        } else if (client.getStatus() != OnlineClient.Status.ONLINE) {
            message.setText(client.isFailing() ? R.string.online_failing : R.string.online_connecting);
            progress.setVisibility(View.VISIBLE);
            actionButton.setVisibility(View.GONE);
        } else if (client.getCalling() != null) {
            message.setText(getString(R.string.online_calling, client.getCalling().name));
            progress.setVisibility(View.VISIBLE);
            actionButton.setVisibility(View.GONE);
            closeButton.setText(R.string.action_cancel);
            closeButton.setOnClickListener(v -> client.cancelCall());
        } else {
            message.setText(client.getFriends().isEmpty()
                    ? R.string.online_no_friends : R.string.online_friends);
            for (OnlineClient.Friend friend : client.getFriends()) addFriend(client, friend);
            actionButton.setText(R.string.online_button_invite);
            actionButton.setOnClickListener(v -> invite());
        }
    }

    private void addFriend(OnlineClient client, OnlineClient.Friend friend) {
        View item = getLayoutInflater().inflate(R.layout.item_link_friend, friendList, false);
        ((TextView) item.findViewById(R.id.friend_name)).setText(friend.name);
        ((TextView) item.findViewById(R.id.friend_status)).setText(!friend.online
                ? R.string.online_status_offline : friend.busy
                ? R.string.online_status_busy : R.string.online_status_online);
        item.findViewById(R.id.friend_dot).getBackground().mutate().setTint(ContextCompat.getColor(
                requireContext(), !friend.online ? R.color.online_dot_offline
                        : friend.busy ? R.color.online_dot_busy : R.color.online_dot));
        item.findViewById(R.id.friend_remove).setOnClickListener(v ->
                ThemeUtils.roundAndShowDialog(requireContext(), new MaterialDialog.Builder(requireContext())
                        .content(R.string.online_remove, friend.name)
                        .positiveText(R.string.action_remove)
                        .negativeText(R.string.action_cancel)
                        .onPositive((dialog, which) -> client.unfriend(friend.id))
                        .build()));
        if (friend.online && !friend.busy) {
            item.setOnClickListener(v -> client.call(friend));
        } else {
            item.findViewById(R.id.friend_text).setAlpha(.55f);
        }
        friendList.addView(item);
    }

    private void invite() {
        if (inviting) return;
        inviting = true;
        ScrambleLink.get().requestInvite(url -> {
            inviting = false;
            if (!isAdded()) return;
            if (url == null) {
                message.setText(R.string.online_invite_failed);
                return;
            }
            startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, getString(R.string.online_invite_text, url)), null));
        });
    }
}
