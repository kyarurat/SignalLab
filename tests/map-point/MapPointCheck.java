package top.kyarurat.signallab;

/** Synthetic projections test the inverse solver, not the accuracy of any map SDK. */
final class MapPointCheck {
    private static final MapPoint.Projection IDENTITY=MapPoint::new;
    private static final double LIMIT=0.000002;
    private static int checked;

    private static MapPoint solve(double lat,double lon,MapPoint.Projection p) {
        int[] calls={0};
        return MapPoint.fromMap(lat,lon,p==null ? null : (a,b)->{
            if(++calls[0]>10)throw new AssertionError("more than 10 forward calls");
            return p.forward(a,b);
        });
    }

    private static boolean valid(double value,double max) {
        double units=value*1e6;
        return Math.abs(value)<=max && Math.abs(units-Math.rint(units))<1e-7;
    }

    private static void roundTrip(String label,double lat,double lon,MapPoint.Projection p) {
        MapPoint target=p.forward(lat,lon);
        MapPoint result=solve(target.lat,target.lon,p);
        if(result==null || !valid(result.lat,90) || !valid(result.lon,180))
            throw new AssertionError(label+" invalid or unrounded coordinates");
        MapPoint back=p.forward(result.lat,result.lon);
        if(!(Math.abs(back.lat-target.lat)<=LIMIT && Math.abs(back.lon-target.lon)<=LIMIT))
            throw new AssertionError(label+" round-trip error");
        checked++;
    }

    private static void reject(String label,double lat,double lon,MapPoint.Projection p) {
        try { solve(lat,lon,p); }
        catch(IllegalArgumentException expected){ checked++;return; }
        throw new AssertionError("accepted "+label);
    }

    public static void main(String[] args) {
        roundTrip("identity",0,0,IDENTITY);
        roundTrip("fractional",-1.23456789,2.34567891,IDENTITY);
        roundTrip("north edge",90,-180,IDENTITY);
        roundTrip("south edge",-89.9999997,179.9999998,IDENTITY);
        roundTrip("offset",3.000001,-7.000002,(a,b)->new MapPoint(a+0.0023,b-0.0045));
        roundTrip("coupled",-0.1234567,0.2345678,
                (a,b)->new MapPoint(a+0.002+0.005*b,b-0.003+0.004*a));

        for(double bad:new double[]{Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,90.0000001,-90.0000001})
            reject("latitude",bad,0,IDENTITY);
        for(double bad:new double[]{Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,180.0000001,-180.0000001})
            reject("longitude",0,bad,IDENTITY);
        reject("null projection",0,0,null);
        reject("absent conversion",0,0,(a,b)->null);
        reject("non-finite conversion",0,0,(a,b)->new MapPoint(Double.NaN,b));
        reject("out-of-bounds conversion",0,180,(a,b)->new MapPoint(a,180.000001));
        reject("out-of-bounds inverse",89.999999,0,(a,b)->new MapPoint(a-0.001,b));
        reject("no convergence on longitude",0,0,(a,b)->new MapPoint(a,0.0000021));
        System.out.println("PASS "+checked+" MapPoint cases (synthetic projections)");
    }
}
