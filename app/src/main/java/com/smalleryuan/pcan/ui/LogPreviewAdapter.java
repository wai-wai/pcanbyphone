package com.smalleryuan.pcan.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;
import com.smalleryuan.pcan.data.DBHelper;
import com.smalleryuan.pcan.ui.LogPreviewAdapter;
import com.smalleryuan.pcan.R;

public class LogPreviewAdapter extends RecyclerView.Adapter<LogPreviewAdapter.PreviewViewHolder> {

    private List<DBHelper.LogRecord> logs = new ArrayList<>();

    public void setLogs(List<DBHelper.LogRecord> logs) {
        this.logs = logs != null ? new ArrayList<>(logs) : new ArrayList<>();
        notifyDataSetChanged();
    }

    public void addLogs(List<DBHelper.LogRecord> newLogs) {
        if (newLogs != null && !newLogs.isEmpty()) {
            this.logs.addAll(newLogs);
            notifyItemRangeInserted(this.logs.size() - newLogs.size(), newLogs.size());
        }
    }

    public void clear() {
        int size = logs.size();
        logs.clear();
        notifyItemRangeRemoved(0, size);
    }

    public int getItemCount() {
        return logs.size();
    }

    @NonNull
    @Override
    public PreviewViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View view = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_log_preview, parent, false);
        return new PreviewViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull PreviewViewHolder holder, int position) {
        DBHelper.LogRecord log = logs.get(position);
        
        holder.tvTime.setText(formatTime(log.time));
        holder.tvType.setText(log.type);
        holder.tvType.setTextColor(holder.itemView.getContext().getResources().getColor(
                "TX".equals(log.type) ? R.color.orange : R.color.green));
        
        holder.tvId.setText(String.format("0x%08X", log.frameId));
        
        String frameFormat;
        if (log.isRtr) {
            frameFormat = "RTR";
        } else if (log.isExtended) {
            frameFormat = "EXT";
        } else {
            frameFormat = "STD";
        }
        holder.tvFormat.setText(frameFormat);
        
        holder.tvDlc.setText(String.valueOf(log.dlc));
        holder.tvData.setText(log.dataStr != null ? log.dataStr : "");
    }

    private String formatTime(long timestamp) {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US);
        return sdf.format(new java.util.Date(timestamp));
    }

    static class PreviewViewHolder extends RecyclerView.ViewHolder {
        TextView tvTime, tvType, tvId, tvFormat, tvDlc, tvData;

        PreviewViewHolder(View itemView) {
            super(itemView);
            tvTime = itemView.findViewById(R.id.tv_preview_time);
            tvType = itemView.findViewById(R.id.tv_preview_type);
            tvId = itemView.findViewById(R.id.tv_preview_id);
            tvFormat = itemView.findViewById(R.id.tv_preview_format);
            tvDlc = itemView.findViewById(R.id.tv_preview_dlc);
            tvData = itemView.findViewById(R.id.tv_preview_data);
        }
    }
}
