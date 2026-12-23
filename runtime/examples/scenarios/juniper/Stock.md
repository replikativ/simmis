# Juniper House · weekend stock

The shop sells ceramic planters. There are 12 on the shelf. The supplier
offers trays of 6 at $9 per planter. The shelf holds 30. See [[Supplier]].

## What would we need for each demand scenario?

Run this cell to compare stockouts. It only computes quantities.

```clojure
(simmis.ui/show
 [[:table ["Order" "Available" "Short at 18" "Short at 26" "Cost"]
   (mapv (fn [n] [n (+ 12 n) (max 0 (- 18 12 n)) (max 0 (- 26 12 n)) (* 9 n)])
         [0 6 12 18])]])
```

Compare the two-tray result with Forecast.xlsx (Stock, cells B7–B11).
Check the proposed order against the shelf limit and budget before deciding.
