public static void connectCarWifi(WifiManager manager, WifiNetworkSpecifier specifier){
    manager.removeNetworkSuggestions(new java.util.ArrayList<>());
    WifiNetworkRequest request = new WifiNetworkRequest.Builder()
            .setNetworkSpecifier(specifier)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build();
    manager.addNetworkRequest(request,null);
}
