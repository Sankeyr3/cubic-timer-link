package com.hatopigeon.cubictimer.fragment.dialog;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.location.LocationManagerCompat;
import androidx.fragment.app.DialogFragment;

import com.hatopigeon.cubicify.R;
import com.hatopigeon.cubictimer.link.ScrambleLink;
import com.hatopigeon.cubictimer.link.ScrambleSession;
import com.hatopigeon.cubictimer.utils.TTIntent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import butterknife.BindView;
import butterknife.ButterKnife;
import butterknife.Unbinder;

/**
 * Connects this device with another one to share the scrambles. One of them has to wait and the
 * other one has to look for it.
 */
@SuppressLint("MissingPermission")
public class ScrambleLinkDialog extends DialogFragment {
    private static final int DISCOVERABLE_SECONDS = 300;

    @BindView(R.id.message) TextView message;
    @BindView(R.id.error) TextView error;
    @BindView(R.id.progress) View progress;
    @BindView(R.id.devices) ViewGroup deviceList;
    @BindView(R.id.button_wait) TextView waitButton;
    @BindView(R.id.button_search) TextView searchButton;
    @BindView(R.id.button_close) TextView closeButton;

    private Unbinder mUnbinder;

    // What the user has chosen, it continues when the permissions are granted
    private boolean wantsToWait;
    private boolean searching;
    private boolean connectedBefore;
    // By address
    private final Map<String, String> devices = new LinkedHashMap<>();

    private ActivityResultLauncher<String[]> permissionLauncher;
    private ActivityResultLauncher<Intent> enableLauncher;
    private ActivityResultLauncher<Intent> discoverableLauncher;

    private final BroadcastReceiver linkReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (TTIntent.ACTION_LINK_CHANGED.equals(intent.getAction())) update();
        }
    };

    private final BroadcastReceiver discoveryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (searching && device != null) {
                addDevice(device, intent.getStringExtra(BluetoothDevice.EXTRA_NAME));
            }
            update();
        }
    };

    public static ScrambleLinkDialog newInstance() {
        return new ScrambleLinkDialog();
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) wantsToWait = savedInstanceState.getBoolean("wantsToWait");

        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                    if (hasPermissions()) proceed();
                    else showError(R.string.link_no_permission);
                });
        enableLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), result -> {
                    if (result.getResultCode() == Activity.RESULT_OK) proceed();
                    else showError(R.string.link_bluetooth_off);
                });
        discoverableLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), result -> {
                    // The result code is the number of seconds
                    if (result.getResultCode() != Activity.RESULT_CANCELED) ScrambleLink.get().listen();
                    else showError(R.string.link_not_visible);
                });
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
        connectedBefore = ScrambleLink.get().getStatus() == ScrambleLink.Status.CONNECTED;

        waitButton.setOnClickListener(v -> {
            wantsToWait = true;
            proceed();
        });
        searchButton.setOnClickListener(v -> {
            wantsToWait = false;
            proceed();
        });
        closeButton.setOnClickListener(v -> {
            if (ScrambleLink.get().getStatus() == ScrambleLink.Status.CONNECTED) {
                ScrambleLink.get().disconnect();
            }
            dismiss();
        });

        TTIntent.registerReceiver(linkReceiver, TTIntent.CATEGORY_UI_INTERACTIONS);
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        // Exported because Bluetooth is not part of the system process
        ContextCompat.registerReceiver(requireContext(), discoveryReceiver, filter,
                ContextCompat.RECEIVER_EXPORTED);
        update();
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("wantsToWait", wantsToWait);
    }

    @Override
    public void onDestroyView() {
        TTIntent.unregisterReceiver(linkReceiver);
        requireContext().unregisterReceiver(discoveryReceiver);
        stopSearching();
        // Nobody can see that it is still waiting without this dialog
        if (!requireActivity().isChangingConfigurations()
                && ScrambleLink.get().getStatus() != ScrambleLink.Status.CONNECTED) {
            ScrambleLink.get().disconnect();
        }
        mUnbinder.unbind();
        super.onDestroyView();
    }

    private static String[] getNeededPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE};
        }
        // Looking for devices needs the location in old versions
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean hasPermissions() {
        if (wantsToWait && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        for (String permission : getNeededPermissions()) {
            if (ContextCompat.checkSelfPermission(requireContext(), permission)
                    != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    /** Does what the user has chosen, after asking for anything that is missing. */
    private void proceed() {
        error.setVisibility(View.GONE);
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            showError(R.string.link_no_bluetooth);
            return;
        }
        if (!hasPermissions()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                Toast.makeText(requireContext(), R.string.ble_permission_content, Toast.LENGTH_LONG).show();
            }
            permissionLauncher.launch(getNeededPermissions());
            return;
        }
        if (wantsToWait) {
            stopSearching();
            // It also enables Bluetooth
            discoverableLauncher.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS));
        } else if (!adapter.isEnabled()) {
            enableLauncher.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
        } else {
            search(adapter);
        }
    }

    private void search(BluetoothAdapter adapter) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            LocationManager manager = (LocationManager) requireContext().getSystemService(Context.LOCATION_SERVICE);
            if (manager != null && !LocationManagerCompat.isLocationEnabled(manager)) {
                showError(R.string.link_location_off);
                return;
            }
        }
        ScrambleLink.get().disconnect();
        searching = true;
        devices.clear();
        // The paired devices can be connected even if they aren't visible
        for (BluetoothDevice device : adapter.getBondedDevices()) addDevice(device, null);
        adapter.cancelDiscovery();
        adapter.startDiscovery();
        update();
    }

    private void stopSearching() {
        if (!searching) return;
        searching = false;
        BluetoothAdapter.getDefaultAdapter().cancelDiscovery();
    }

    private void addDevice(BluetoothDevice device, @Nullable String name) {
        BluetoothClass type = device.getBluetoothClass();
        if (type != null) {
            // Tablets can be any of them. Hide headphones, watches, TVs...
            int major = type.getMajorDeviceClass();
            if (major != BluetoothClass.Device.Major.PHONE
                    && major != BluetoothClass.Device.Major.COMPUTER
                    && major != BluetoothClass.Device.Major.UNCATEGORIZED) return;
        }
        if (name == null) name = device.getName();
        // The name may arrive later
        if (name != null) devices.put(device.getAddress(), name);
    }

    private void showError(int text) {
        error.setText(text);
        error.setVisibility(View.VISIBLE);
    }

    private void update() {
        if (message == null || !isAdded()) return;
        ScrambleLink link = ScrambleLink.get();
        ScrambleLink.Status status = link.getStatus();

        if (status == ScrambleLink.Status.CONNECTED && !connectedBefore) {
            // The timer shows it
            if (isResumed()) dismiss();
            else dismissAllowingStateLoss();
            return;
        }

        boolean discovering = false;
        switch (status) {
            case CONNECTED:
                ScrambleSession.State state = link.getState();
                if (state != null) message.setText(getString(R.string.link_connected_message, state.peerName));
                break;
            case LISTENING:
                message.setText(getString(R.string.link_waiting_message, ScrambleLink.getMyName()));
                break;
            case CONNECTING:
                message.setText(R.string.link_connecting);
                break;
            default:
                if (searching) {
                    discovering = BluetoothAdapter.getDefaultAdapter().isDiscovering();
                    message.setText(devices.isEmpty() && !discovering
                            ? R.string.link_nothing_found : R.string.link_search_message);
                } else {
                    message.setText(R.string.link_intro);
                }
                if (link.hasConnectionFailed()) showError(R.string.link_failed);
        }

        boolean idle = status == ScrambleLink.Status.IDLE;
        progress.setVisibility(discovering || status == ScrambleLink.Status.LISTENING
                || status == ScrambleLink.Status.CONNECTING ? View.VISIBLE : View.GONE);
        waitButton.setVisibility(idle && !searching ? View.VISIBLE : View.GONE);
        searchButton.setVisibility(idle && !discovering ? View.VISIBLE : View.GONE);
        searchButton.setText(searching ? R.string.link_button_search_again : R.string.link_button_search);
        closeButton.setText(status == ScrambleLink.Status.CONNECTED
                ? R.string.link_button_disconnect : R.string.action_cancel);

        deviceList.removeAllViews();
        if (idle && searching) {
            List<Map.Entry<String, String>> entries = new ArrayList<>(devices.entrySet());
            for (Map.Entry<String, String> entry : entries) {
                TextView item = (TextView) getLayoutInflater()
                        .inflate(R.layout.item_link_device, deviceList, false);
                item.setText(entry.getValue());
                item.setOnClickListener(v -> {
                    error.setVisibility(View.GONE);
                    BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                    adapter.cancelDiscovery();
                    ScrambleLink.get().connect(adapter.getRemoteDevice(entry.getKey()));
                });
                deviceList.addView(item);
            }
        }
    }
}
