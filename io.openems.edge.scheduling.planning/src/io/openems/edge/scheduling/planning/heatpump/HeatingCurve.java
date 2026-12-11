package io.openems.edge.scheduling.planning.heatpump;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The supply temperature of the space heating circuit as a function of the
 * outdoor temperature: linear between the points, flat outside them.
 */
public final class HeatingCurve {

	private record Point(double outdoorC, double supplyC) {
	}

	private final List<Point> points;

	private HeatingCurve(List<Point> points) {
		this.points = points;
	}

	/**
	 * Parses the points.
	 *
	 * @param points e.g. {@code "-10=45, 15=25"}: outdoor = supply (°C)
	 * @return the curve
	 * @throws IllegalArgumentException without points or if one can't be read
	 */
	public static HeatingCurve parse(String points) {
		var list = new ArrayList<Point>();
		for (var item : points.split(",")) {
			if (item.isBlank()) {
				continue;
			}
			var parts = item.split("=");
			if (parts.length != 2) {
				throw new IllegalArgumentException("Heating curve point must be outdoor=supply, not [" + item + "]");
			}
			list.add(new Point(Double.parseDouble(parts[0].trim()), Double.parseDouble(parts[1].trim())));
		}
		if (list.isEmpty()) {
			throw new IllegalArgumentException("The heating curve has no points");
		}
		list.sort(Comparator.comparingDouble(Point::outdoorC));
		return new HeatingCurve(List.copyOf(list));
	}

	/**
	 * The supply temperature.
	 *
	 * @param outdoorC the outdoor temperature, in °C
	 * @return the supply temperature, in °C
	 */
	public double supplyC(double outdoorC) {
		var first = this.points.get(0);
		if (outdoorC <= first.outdoorC()) {
			return first.supplyC();
		}
		for (var i = 1; i < this.points.size(); i++) {
			var a = this.points.get(i - 1);
			var b = this.points.get(i);
			if (outdoorC <= b.outdoorC()) {
				var fraction = (outdoorC - a.outdoorC()) / (b.outdoorC() - a.outdoorC());
				return a.supplyC() + fraction * (b.supplyC() - a.supplyC());
			}
		}
		return this.points.get(this.points.size() - 1).supplyC();
	}
}
