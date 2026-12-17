# Fixed public benchmark. No external PDK, power distribution or manufacturing claims.
read_lef tutorial.lef
read_liberty tutorial.lib
read_verilog chain.v
link_design chain
read_sdc chain.sdc
initialize_floorplan -die_area {0 0 40 40} -core_area {4 4 36 36} -site EH_SITE
make_tracks
set_wire_rc -layer metal2
set_routing_layers -signal metal1-metal3
place_pins -hor_layers metal3 -ver_layers metal2
global_placement -density 0.25
detailed_placement
check_placement -verbose
global_route -guide_file routing.guide
detailed_route -output_drc violations.rpt -droute_end_iter 8
if {![design_is_routed]} { error "Signal nets remain unrouted" }
estimate_parasitics -global_routing
report_checks -from [get_ports A] -to [get_ports Y] -digits 6
report_worst_slack -max -digits 6
write_def routed.def
puts "EH_ROUTE_COMPLETE"
exit
