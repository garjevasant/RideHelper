package com.vasant.cab

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.vasant.cab.databinding.ItemSpeedLogBinding
import java.util.Locale

class SpeedLogAdapter : RecyclerView.Adapter<SpeedLogAdapter.Holder>() {
    private val items = ArrayList<SpeedLog>(40)

    fun replace(values: List<SpeedLog>) {
        items.clear()
        items.addAll(values)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemSpeedLogBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    class Holder(private val b: ItemSpeedLogBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: SpeedLog) {
            b.time.text = item.timestamp
            b.app.text = item.app
            b.fare.text = String.format(Locale.US, "\u20B9%.0f", item.fare)
            b.status.text = item.status
            b.speed.text = "\u26A1 ${item.executionMs} ms"
            b.stripe.setBackgroundResource(
                when (item.app.lowercase()) {
                    "uber", "ubercab" -> R.drawable.bg_stripe_uber
                    "rapido", "rider" -> R.drawable.bg_stripe_rapido
                    else -> R.drawable.bg_stripe_ola
                }
            )
        }
    }
}
