package io.github.jerzus.alarmless

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.jerzus.alarmless.databinding.ItemAlarmBinding

/** One row per Alarm, with its Occurrence while it has one. */
class AlarmAdapter(
    private val listener: Listener,
) : ListAdapter<Pair<Alarm, Occurrence?>, AlarmAdapter.Holder>(DIFF) {

    interface Listener {
        fun onToggle(alarm: Alarm, enabled: Boolean)
        fun onClick(alarm: Alarm)
        fun onDelete(alarm: Alarm)
        fun onSkip(alarm: Alarm, skip: Boolean)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemAlarmBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(position)
    }

    inner class Holder(private val binding: ItemAlarmBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(position: Int) {
            val context = binding.root.context
            binding.enabled.setOnCheckedChangeListener(null)
            val (alarm, occurrence) = getItem(position)
            binding.time.text = AlarmFormatter.time(alarm)
            binding.label.text = alarm.label.ifBlank { context.getString(R.string.app_name) }
            binding.repeat.text = AlarmFormatter.repeat(context, alarm)
            binding.enabled.isChecked = alarm.enabled

            // During its Occurrence the only way out is the alarm screen
            // (MainActivity also refuses at click time, see openIfInOccurrence).
            val skipped = alarm.enabled && alarm.isSkipped(System.currentTimeMillis())
            val status = occurrence?.let { AlarmFormatter.status(context, it) }
                ?: if (skipped) context.getString(R.string.skips, AlarmFormatter.day(context, alarm.skippedTrigger!!)) else null
            binding.status.visibility = if (status == null) View.GONE else View.VISIBLE
            binding.status.text = status
            binding.enabled.isEnabled = occurrence == null
            binding.delete.visibility = if (occurrence == null) View.VISIBLE else View.INVISIBLE
            binding.skip.visibility =
                if (occurrence == null && alarm.enabled && alarm.isRepeating) View.VISIBLE else View.GONE
            binding.skip.setText(if (skipped) R.string.undo_skip else R.string.skip_next)

            binding.enabled.setOnCheckedChangeListener { _, checked ->
                current()?.let { listener.onToggle(it, checked) }
            }
            // The button's own label decides: a stale "Undo skip" never skips.
            binding.skip.setOnClickListener { current()?.let { listener.onSkip(it, skip = !skipped) } }
            binding.root.setOnClickListener { current()?.let(listener::onClick) }
            binding.delete.setOnClickListener { current()?.let(listener::onDelete) }
        }

        /** Resolves the current item at click time so handlers never see a stale bind-time copy. */
        private fun current(): Alarm? {
            val position = bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return null
            return getItem(position).first
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Pair<Alarm, Occurrence?>>() {
            override fun areItemsTheSame(oldItem: Pair<Alarm, Occurrence?>, newItem: Pair<Alarm, Occurrence?>): Boolean =
                oldItem.first.id == newItem.first.id

            // Alarm and Occurrence are data classes, so structural equality covers every field.
            override fun areContentsTheSame(oldItem: Pair<Alarm, Occurrence?>, newItem: Pair<Alarm, Occurrence?>): Boolean =
                oldItem == newItem
        }
    }
}
