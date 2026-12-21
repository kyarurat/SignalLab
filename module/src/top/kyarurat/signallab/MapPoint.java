package top.kyarurat.signallab;

/** A coordinate in degrees. Only fromMap() translates a map tap to a GPS point. */
final class MapPoint {
    interface Projection { MapPoint forward(double lat,double lon); }
    final double lat,lon;

    MapPoint(double lat,double lon) {
        if(!(lat>=-90 && lat<=90 && lon>=-180 && lon<=180))throw new IllegalArgumentException();
        this.lat=lat;
        this.lon=lon;
    }

    private static double round(double value) {
        return Math.round(value*1_000_000d)/1_000_000d;
    }

    // Reuse the exact GPS-to-map converter used by the marker. Only accept a
    // rounded WGS84 point whose visible position agrees with the user's tap.
    static MapPoint fromMap(double lat,double lon,Projection projection) {
        if(projection==null)throw new IllegalArgumentException();
        MapPoint target=new MapPoint(lat,lon);
        MapPoint guess=new MapPoint(round(lat),round(lon));
        for(int i=0;i<10;i++){
            MapPoint shown=projection.forward(guess.lat,guess.lon);
            if(shown==null)break;
            double dy=target.lat-shown.lat,dx=target.lon-shown.lon;
            if(Math.abs(dy)<=0.000002 && Math.abs(dx)<=0.000002)return guess;
            guess=new MapPoint(round(guess.lat+dy),round(guess.lon+dx));
        }
        throw new IllegalArgumentException("无法确认选点坐标");
    }
}
